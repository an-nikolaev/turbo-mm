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
    @Volatile private var foregroundAccount: String? = null

    internal fun prefs(context: Context) = context.getSharedPreferences("background-checks", Context.MODE_PRIVATE)
    // SharedPreferences rewrites its entire XML on a timestamp change. Keep frequent status
    // updates away from the much larger membership snapshot, including quiet/failed ticks.
    internal fun status(context: Context) = context.getSharedPreferences("background-check-status", Context.MODE_PRIVATE)

    private fun history(context: Context, generation: String?): SharedPreferences =
        status(context).takeIf { generation != null && it.getString(GENERATION, null) == generation }
            ?: prefs(context) // Existing installation, before the first check after upgrade.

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

    private data class Subscription(val scope: Context, val generation: String, val minutes: Int)

    private fun subscriptions(context: Context, includeCurrent: Boolean = true): List<Subscription> {
        val keys = AccountStore(context).keys()
        return (if (includeCurrent && context.accountKey !in keys) keys + context.accountKey else keys).mapNotNull { key ->
            val scope = context.forAccount(key)
            val generation = prefs(scope).getString(GENERATION, null) ?: return@mapNotNull null
            Subscription(scope, generation, options(scope).intervalMinutes)
        }
    }

    // The persisted job is just one clock for the app. Look up current opt-ins on each tick.
    // Do not reset the clock whenever an account with a longer interval joins or leaves.
    private fun schedule(context: Context, jobs: JobScheduler, interval: Int? = null): Boolean {
        val enrolled = subscriptions(context)
        if (enrolled.isEmpty()) {
            jobs.cancel(PERIODIC)
            jobs.cancel(INITIAL)
            return true
        }
        val requests = jobs.getPendingJob(INITIAL)?.extras
        if (requests != null && enrolled.none { requests.request(it.generation) != null }) jobs.cancel(INITIAL)
        val minutes = enrolled.minOf {
            if (interval != null && it.scope.accountKey == context.accountKey) interval else it.minutes
        }
        val current = jobs.getPendingJob(PERIODIC)
        if (current?.intervalMillis == minutes * 60_000L) return true
        val periodic = JobInfo.Builder(PERIODIC, ComponentName(context, UnreadJobService::class.java))
            .setExtras(PersistableBundle().apply { putString(GENERATION, enrolled.first().generation) })
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true).setPeriodic(minutes * 60_000L).build()
        return jobs.schedule(periodic) == JobScheduler.RESULT_SUCCESS
    }

    // Only opaque, per-opt-in generations enter JobScheduler. Preserve a pending first
    // snapshot or manual refresh of another account when scheduling while offline.
    private fun PersistableBundle.request(generation: String): Boolean? = when {
        containsKey(generation) -> getBoolean(generation)
        getString(GENERATION) == generation -> getBoolean(MANUAL, false) // Pre-multi-account job.
        else -> null
    }

    private fun request(context: Context, jobs: JobScheduler, generation: String, manual: Boolean): Boolean {
        val old = jobs.getPendingJob(INITIAL)?.extras
        val requests = PersistableBundle().apply {
            for (item in subscriptions(context)) {
                old?.request(item.generation)?.let { putBoolean(item.generation, it) }
            }
            putBoolean(generation, manual)
        }
        val job = JobInfo.Builder(INITIAL, ComponentName(context, UnreadJobService::class.java))
            .setExtras(requests).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(requests.keySet().any { !requests.getBoolean(it) })
            .setMinimumLatency(0).build()
        return jobs.schedule(job) == JobScheduler.RESULT_SUCCESS
    }

    @Synchronized
    fun update(context: Context, value: NotificationOptions): Boolean {
        val store = prefs(context)
        if (!enabled(context)) return false
        val old = options(context)
        if (old == value) return true
        if (old.intervalMinutes != value.intervalMinutes) {
            // Replace only the periodic job. Keep the current snapshot and any pending first or manual check.
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
            if (!runCatching { schedule(context, jobs, value.intervalMinutes) }.getOrDefault(false)) {
                runCatching { schedule(context, jobs) }
                return false
            }
        }
        val edit = store.edit().withOptions(value)
        if (value != old.copy(intervalMinutes = value.intervalMinutes)) {
            edit.remove(KEY).remove(TARGET)
            clearNotice(context)
        }
        edit.apply()
        return true
    }

    fun diagnostics(context: Context): CheckDiagnostics = with(prefs(context)) {
        val scheduled = runCatching {
            val job = context.getSystemService(JobScheduler::class.java)?.getPendingJob(PERIODIC)
            job != null && contains(GENERATION) && job.intervalMillis == subscriptions(context).minOf { it.minutes } * 60_000L
        }.getOrDefault(false)
        val last = history(context, getString(GENERATION, null))
        CheckDiagnostics(CheckResult.entries.find { it.name == last.getString("result", null) },
            last.getLong("attempt", 0), last.getLong("last", 0), scheduled)
    }

    @Synchronized
    fun checkNow(context: Context): Boolean {
        val generation = prefs(context).getString(GENERATION, null) ?: return false
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
        if (!allowed(context)) return false
        return runCatching { request(context, jobs, generation, manual = true) }.getOrDefault(false)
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
            if (schedule(context, jobs) && request(context, jobs, generation, manual = false)) return true
        } catch (_: RuntimeException) {
            // A device may restrict scheduling. Roll back only this opt-in.
        }
        disable(context, keepOptions = true)
        return false
    }

    @Synchronized
    fun disable(context: Context, keepOptions: Boolean = false) {
        clear(context, keepOptions)
        reschedule(context)
    }

    private fun clear(context: Context, keepOptions: Boolean) {
        val edit = prefs(context).edit().clear()
        if (keepOptions) edit.withOptions(options(context))
        edit.apply()
        status(context).edit().clear().apply()
        runCatching { clearNotice(context) }
    }

    @Synchronized
    private fun reschedule(context: Context) {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        runCatching { schedule(context, jobs) }
    }

    private fun noticeTag(context: Context) = context.accountKey.takeUnless { it == FIRST_ACCOUNT }

    private fun clearNotice(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(noticeTag(context), NOTICE)
    }

    @Synchronized
    fun foreground(context: Context, active: Boolean) {
        if (active) {
            foregroundAccount = context.accountKey
            if (enabled(context)) clearNotice(context)
        } else if (foregroundAccount == context.accountKey) foregroundAccount = null
    }

    private fun active(context: Context, generation: String) =
        prefs(context).getString(GENERATION, null) == generation && allowed(context)

    private fun SharedPreferences.Editor.result(value: CheckResult, now: Long) =
        putString("result", value.name).putLong("attempt", now)

    @Synchronized
    private fun record(context: Context, generation: String, result: CheckResult) {
        if (prefs(context).getString(GENERATION, null) != generation) return
        val now = System.currentTimeMillis()
        val last = if (result == CheckResult.Baseline || result == CheckResult.Updated) now
            else history(context, generation).getLong("last", 0)
        status(context).edit().putString(GENERATION, generation).result(result, now).putLong("last", last).apply()
    }

    suspend fun run(context: Context, params: JobParameters) {
        runBatch(context, if (params.jobId == INITIAL) params.extras else null)
    }

    internal suspend fun runBatch(
        context: Context, requests: PersistableBundle?,
        fetch: suspend (ServerSession) -> List<BackgroundUnread> = BackgroundTransport()::fetchBackgroundUnread,
    ) {
        val enrolled = synchronized(this) { subscriptions(context, includeCurrent = false) }
        val shortest = enrolled.minOfOrNull { it.minutes } ?: return
        var expired = false
        try {
            for ((scope, generation, minutes) in enrolled) {
                currentCoroutineContext().ensureActive()
                val manual = if (requests == null) false else requests.request(generation) ?: continue
                try {
                    check(scope, generation, requests != null, manual,
                        pace = requests == null && minutes > shortest,
                        onExpired = { clear(scope, false); expired = true }, fetch = fetch)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    record(scope, generation, CheckResult.Failed)
                }
            }
        } finally {
            // Replacing a running job can cancel it. Finish the other accounts first.
            if (expired) reschedule(context)
        }
    }

    internal suspend fun check(
        context: Context, generation: String, initial: Boolean, manual: Boolean,
        load: () -> ServerSession? = { AccountStore(context).session(context.accountKey).load() },
        pace: Boolean = false, onExpired: () -> Unit = { disable(context) },
        fetch: suspend (ServerSession) -> List<BackgroundUnread> = BackgroundTransport()::fetchBackgroundUnread,
    ) = serial.withLock {
        val store = prefs(context)
        val history = history(context, generation)
        val attempt = history.getLong("attempt", 0)
        if (pace && !backgroundCheckDue(options(context).intervalMinutes, attempt)) {
            return@withLock
        }
        if (!active(context, generation)) {
            record(context, generation, CheckResult.Blocked)
            return@withLock
        }
        if (!manual && store.contains("snapshot") && options(context).silent()) {
            record(context, generation, CheckResult.Quiet)
            return@withLock
        }
        // The initial and periodic jobs can run back to back when connectivity returns.
        // Coalesce duplicate failed requests as we already do successful ones.
        if (!manual && System.currentTimeMillis() - attempt in 0L until 60_000L) {
            when (history.getString("result", null)) {
                CheckResult.Network.name, CheckResult.Server.name, CheckResult.Incomplete.name, CheckResult.Failed.name ->
                    return@withLock
            }
        }
        val session = runCatching { load() }.getOrNull()
        if (session == null) {
            record(context, generation, CheckResult.Session)
            return@withLock
        }
        // A new login or server must never inherit counts from the previous one.
        val owner = session.backgroundOwner()
        fun stillOwner() = runCatching { load()?.backgroundOwner() }.getOrNull() == owner
        val baseline = if (store.getString("owner", null) == owner) store.getString("snapshot", null) else null
        val previous by lazy(LazyThreadSafetyMode.NONE) {
            decodeBackgroundUnread(baseline)?.takeIf { it.isNotEmpty() }
        }
        if (!manual) {
            val recent = System.currentTimeMillis() - history.getLong("last", 0) in 0L until 60_000L
            if ((initial || recent) && previous != null) return@withLock
            // A partial read can lower the baseline and reveal a later delivery (5 -> 1 -> 2).
            // Keep tracking muted and disabled categories too, since their settings can change.
            if (foregroundAccount == context.accountKey && previous?.all { it.direct == 0L && it.mentions == 0L } == true) {
                record(context, generation, CheckResult.Foreground)
                return@withLock
            }
        }
        if (!active(context, generation)) return@withLock
        val rows = try {
            fetch(session)
        } catch (e: ChatHttpException) {
            if (e.status == 401) {
                // Changing notification settings cannot make an expired token valid again.
                // Only the exact login that made this request may be revoked.
                val revoked = synchronized(this) {
                    val removed = synchronized(accountIndexLock) {
                        AccountStore(context).session(context.accountKey).revoke(owner)
                    }
                    if (removed) onExpired()
                    removed
                }
                if (revoked) withContext(NonCancellable + Dispatchers.IO) {
                    BackgroundExpiry.finish(context, owner)
                }
            } else record(context, generation, CheckResult.Server)
            return@withLock
        } catch (_: IncompleteMemberships) {
            record(context, generation, CheckResult.Incomplete)
            return@withLock
        } catch (_: IOException) {
            record(context, generation, CheckResult.Network)
            return@withLock
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            record(context, generation, CheckResult.Failed)
            return@withLock
        }
        val snapshot = encodeBackgroundUnread(rows)
        // Most unchanged checks need no JSON decoding. The server can reorder memberships
        // between responses, so compare the sets before rewriting a reordered snapshot.
        val unchanged = snapshot == baseline || previous?.let {
            it.size == rows.size && it.toHashSet() == rows.toHashSet()
        } == true
        val first = !unchanged && previous == null
        currentCoroutineContext().ensureActive()
        if (!stillOwner()) return@withLock
        synchronized(this) {
            if (!active(context, generation)) return@withLock
            val policy = options(context)
            // Recheck after IO. A periodic task can straddle the quiet-hours boundary.
            val quiet = policy.silent()
            if (!first && !manual && quiet) {
                record(context, generation, CheckResult.Quiet)
                return@withLock
            }
            val existing = target(store)
            val stale = existing != null && (first ||
                rows.none { it.channelId == existing.channelId && policy.accepts(it) })
            if (unchanged && !stale) {
                record(context, generation, CheckResult.Updated)
                return@withLock
            }
            val notice = if (unchanged) null else backgroundNotice(previous, rows, policy)
            val edit = store.edit()
            if (foregroundAccount != context.accountKey && !quiet && !manual && notice?.target != null) {
                val key = UUID.randomUUID().toString()
                try {
                    notify(context, notice.delta, key)
                } catch (_: RuntimeException) {
                    record(context, generation, CheckResult.Failed)
                    return@withLock
                }
                edit.putString(KEY, key).putString(TARGET, encodeBackgroundUnread(listOf(notice.target)))
            } else if (stale) {
                clearNotice(context)
                edit.remove(KEY).remove(TARGET)
            }
            if (!unchanged) edit.putString("owner", owner).putString("snapshot", snapshot)
            edit.apply()
            record(context, generation, if (first) CheckResult.Baseline else CheckResult.Updated)
        }
    }

    // MainActivity is exported. Never route to a channel supplied by an incoming intent.
    // The only accepted value is an opaque, single-use key held in this installation.
    internal fun tap(intent: Intent): String? =
        if (intent.action == TAP) runCatching { intent.getStringExtra(KEY) }.getOrNull()?.takeIf { it.length == 36 }
        else null

    internal fun launch(context: Context, key: String): Intent =
        Intent(context, MainActivity::class.java).setAction(TAP).putExtra(KEY, key)
            // Extras are not part of PendingIntent identity. Keep the default identity on upgrade.
            .apply { noticeTag(context)?.let { addCategory("dev.mmalt.notice.$it") } }
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun target(store: SharedPreferences) = decodeBackgroundUnread(store.getString(TARGET, null))?.singleOrNull()

    // Called on IO only, for a tap while signed in.
    internal fun destination(context: Context, key: String): BackgroundUnread? {
        val store = prefs(context)
        if (store.getString(KEY, null) != key) return null
        val owner = runCatching {
            AccountStore(context).session(context.accountKey).load()?.backgroundOwner()
        }.getOrNull() ?: return null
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
        context.getSystemService(NotificationManager::class.java)?.notify(noticeTag(context), NOTICE, notification)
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
