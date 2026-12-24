package dev.mmalt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.PersistableBundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class BackgroundJobTest {
    // Give the test its own register. Even a real JobScheduler callback cannot discover
    // these synthetic sessions through the application's account index.
    private inline fun withAccounts(test: (Context, Context, Context) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(base.packageName.endsWith(".debug") && BackgroundChecks.allowed(base))
        assumeTrue(AccountStore(base).keys().isEmpty() && !BackgroundChecks.enabled(base))
        val scheduler = checkNotNull(base.getSystemService(JobScheduler::class.java))
        assumeTrue(scheduler.allPendingJobs.none { it.service.className == UnreadJobService::class.java.name })
        val index = base.getSharedPreferences("test-background-accounts", Context.MODE_PRIVATE)
        index.edit().clear().commit()
        val app = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                if (name == "account-index") index else super.getSharedPreferences(name, mode)
        }
        val accounts = AccountStore(app)
        val keys = listOf(accounts.newKey(), accounts.newKey())
        try {
            keys.forEachIndexed { i, key ->
                accounts.add(ServerSession("https://background.example.invalid", "session-$i").apply {
                    identify((if (i == 0) "a" else "b").repeat(26), "person$i")
                }, key)
            }
            test(app, app.forAccount(keys.first()), app.forAccount(keys.last()))
        } finally {
            for (key in keys) {
                val scope = app.forAccount(key)
                BackgroundChecks.foreground(scope, false)
                BackgroundChecks.disable(scope)
                TodoReminders.clear(scope)
                accounts.session(key).clear()
                accounts.forget(key)
            }
            index.edit().clear().commit()
        }
    }

    @Test fun accountsShareOneClockWithoutSharingOptInsOrOptions() = withAccounts { app, a, b ->
        val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
        fun periods() = scheduler.allPendingJobs.filter {
            it.service.className == UnreadJobService::class.java.name && it.isPeriodic
        }.map { it.intervalMillis / 60_000L }
        assertTrue(BackgroundChecks.enable(a))
        val policy = NotificationOptions(mentions = false, intervalMinutes = 60)
        assertTrue(BackgroundChecks.update(a, policy))
        assertEquals(listOf(60L), periods())
        assertFalse(BackgroundChecks.enabled(b))
        assertTrue(BackgroundChecks.enable(b))
        assertEquals(NotificationOptions(), BackgroundChecks.options(b))
        assertEquals(listOf(15L), periods())
        assertTrue(BackgroundChecks.update(b, NotificationOptions(intervalMinutes = 30)))
        assertEquals(listOf(30L), periods())
        assertTrue(BackgroundChecks.diagnostics(a).scheduled)
        assertTrue(BackgroundChecks.diagnostics(b).scheduled)
        BackgroundChecks.disable(b)
        assertEquals(listOf(60L), periods())
        assertEquals(policy, BackgroundChecks.options(a))
        assertFalse(BackgroundChecks.diagnostics(b).scheduled)
        BackgroundChecks.disable(a)
        assertTrue(periods().isEmpty())
    }

    @Test fun batchesPaceEachAccountAndOpaqueTapsStayBoundToTheirOwner() = runBlocking<Unit> {
        withAccounts { app, a, b ->
            val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
            manager.createNotificationChannel(NotificationChannel(BackgroundChecks.CHANNEL, "DM",
                NotificationManager.IMPORTANCE_DEFAULT))
            val first = BackgroundChecks.prefs(a)
            val second = BackgroundChecks.prefs(b)
            val firstGen = java.util.UUID.randomUUID().toString()
            val secondGen = java.util.UUID.randomUUID().toString()
            first.edit().putString("generation", firstGen).apply()
            second.edit().putString("generation", secondGen).putInt("interval", 60).apply()
            val row = BackgroundUnread("c".repeat(26), 1, 0, 0, 2)
            val called = mutableListOf<String>()
            suspend fun run(count: Long, requested: PersistableBundle? = null) {
                called.clear()
                BackgroundChecks.runBatch(app, requested) {
                    called.add(it.username)
                    listOf(row.copy(direct = count))
                }
            }
            run(0)
            assertEquals(listOf("person0", "person1"), called)
            assertNull(first.getString("one_time", null))
            assertNull(second.getString("one_time", null))
            BackgroundChecks.foreground(a, true)
            BackgroundChecks.status(a).edit().putLong("last", 1).apply()
            run(1)
            assertTrue(called.isEmpty()) // A is open, B is not due.
            run(1, PersistableBundle().apply { putBoolean(secondGen, true) })
            assertEquals(listOf("person1"), called)
            assertNull(second.getString("one_time", null))
            BackgroundChecks.status(b).edit().putLong("last", 1).putLong("attempt", 1).apply()
            run(2)
            assertEquals(listOf("person1"), called)
            val keyB = checkNotNull(second.getString("one_time", null))
            assertEquals(b.accountKey, notificationAccount(app, keyB, null))
            assertNull(BackgroundChecks.destination(a, keyB))
            BackgroundChecks.foreground(a, false)
            run(3)
            assertEquals(listOf("person0"), called)
            val keyA = checkNotNull(first.getString("one_time", null))
            assertEquals(a.accountKey, notificationAccount(app, keyA, null))
            assertFalse(BackgroundChecks.launch(a, keyA).filterEquals(BackgroundChecks.launch(b, keyB)))
            assertFalse(BackgroundChecks.consume(b, keyA))
            assertTrue(BackgroundChecks.consume(a, keyA))
            assertNull(notificationAccount(app, keyA, null))
            BackgroundChecks.disable(a)
            assertEquals(b.accountKey, notificationAccount(app, keyB, null))
            assertTrue(BackgroundChecks.consume(b, keyB))
        }
    }

    @Test fun expiredAccountCannotStopAnotherOrInvalidateAReplacementLogin() = runBlocking<Unit> {
        withAccounts { app, a, b ->
            for (scope in listOf(a, b)) BackgroundChecks.prefs(scope).edit()
                .putString("generation", java.util.UUID.randomUUID().toString()).apply()
            val accounts = AccountStore(app)
            val row = BackgroundUnread("c".repeat(26), 1, 0, 0, 2)
            BackgroundChecks.runBatch(app, null) { session ->
                if (session.username == "person0") throw ChatHttpException(401)
                listOf(row)
            }
            assertFalse(BackgroundChecks.enabled(a))
            assertEquals(CheckResult.Baseline, BackgroundChecks.diagnostics(b).result)
            BackgroundChecks.status(b).edit().putLong("last", 1).apply()
            BackgroundChecks.runBatch(app, null) { old ->
                accounts.session(b.accountKey).save(ServerSession(old.origin, "new-session"))
                throw ChatHttpException(401)
            }
            assertTrue(BackgroundChecks.enabled(b))
            assertEquals(1L, BackgroundChecks.diagnostics(b).successfulAt)
        }
    }

    @Test fun duplicateNetworkFailuresAreCoalescedPerAccountWithoutBlockingManualRefresh() = runBlocking<Unit> {
        withAccounts { app, a, b ->
            val first = java.util.UUID.randomUUID().toString()
            val second = java.util.UUID.randomUUID().toString()
            BackgroundChecks.prefs(a).edit().putString("generation", first).apply()
            BackgroundChecks.prefs(b).edit().putString("generation", second).apply()
            val calls = mutableListOf<String>()
            val row = BackgroundUnread("c".repeat(26), 1, 0, 0)
            repeat(10) {
                BackgroundChecks.runBatch(app, null) { session ->
                    calls.add(session.username)
                    if (session.username == "person0") throw java.io.IOException()
                    listOf(row)
                }
            }
            assertEquals(listOf("person0", "person1"), calls)
            assertEquals(CheckResult.Network, BackgroundChecks.diagnostics(a).result)
            assertEquals(CheckResult.Baseline, BackgroundChecks.diagnostics(b).result)
            BackgroundChecks.runBatch(app, PersistableBundle().apply { putBoolean(first, true) }) { session ->
                calls.add(session.username)
                listOf(row)
            }
            assertEquals(listOf("person0", "person1", "person0"), calls)
            assertEquals(CheckResult.Baseline, BackgroundChecks.diagnostics(a).result)
        }
    }

    @Test fun repeatedChecksLeaveLargeSnapshotsAloneAndDropStaleNotices() = runBlocking<Unit> {
        withAccounts { app, a, b ->
            val first = BackgroundChecks.prefs(a)
            val second = BackgroundChecks.prefs(b)
            val requests = PersistableBundle()
            for (store in listOf(first, second)) {
                val generation = java.util.UUID.randomUUID().toString()
                store.edit().putString("generation", generation).apply()
                requests.putBoolean(generation, true)
            }
            val rows = List(1000) { BackgroundUnread(it.toString().padStart(26, 'a'), 1, 0, 0, 2) }
            BackgroundChecks.runBatch(app, requests) { rows }
            val initial = first.all
            val other = second.all
            assertTrue(checkNotNull(first.getString("snapshot", null)).length > 40_000)
            var calls = 0
            repeat(6) { index ->
                BackgroundChecks.runBatch(app, requests) {
                    calls++
                    if (index % 2 == 0) rows else rows.asReversed()
                }
                assertEquals(initial, first.all)
                assertEquals(other, second.all)
            }
            assertEquals(12, calls)
            assertEquals(CheckResult.Updated, BackgroundChecks.diagnostics(a).result)
            assertEquals(CheckResult.Updated, BackgroundChecks.diagnostics(b).result)

            // A change to a single count is meaningful. The other user's baseline stays untouched.
            val changed = rows.dropLast(1) + rows.last().copy(direct = 1)
            BackgroundChecks.runBatch(app, requests) { if (it.username == "person0") changed else rows }
            assertEquals(changed, decodeBackgroundUnread(first.getString("snapshot", null)))
            assertEquals(other, second.all)

            // Simulate a leftover target from a policy that no longer accepts DMs.
            first.edit().putBoolean("direct", false).putString("one_time", java.util.UUID.randomUUID().toString())
                .putString("destination", encodeBackgroundUnread(listOf(changed.last()))).apply()
            BackgroundChecks.runBatch(app, requests) { if (it.username == "person0") changed else rows }
            assertFalse(first.contains("one_time"))
            assertFalse(first.contains("destination"))
        }
    }

    @Test fun legacySuccessAndPacingSurviveUpgradeAndFailureButNotANewSubscription() = runBlocking<Unit> {
        withAccounts { app, a, b ->
            val first = java.util.UUID.randomUUID().toString()
            val second = java.util.UUID.randomUUID().toString()
            val store = BackgroundChecks.prefs(b)
            val session = checkNotNull(AccountStore(app).session(b.accountKey).load())
            val row = BackgroundUnread("c".repeat(26), 1, 1, 0)
            BackgroundChecks.prefs(a).edit().putString("generation", first).apply()
            store.edit().putString("generation", second).putInt("interval", 60)
                .putString("owner", session.backgroundOwner()).putString("snapshot", encodeBackgroundUnread(listOf(row)))
                .putString("result", "Updated").putLong("attempt", System.currentTimeMillis()).putLong("last", 42L).apply()
            val legacy = store.all
            val calls = mutableListOf<String>()
            BackgroundChecks.runBatch(app, null) { calls.add(it.username); listOf(row) }
            assertEquals(listOf("person0"), calls)
            assertEquals(42L, BackgroundChecks.diagnostics(b).successfulAt)
            BackgroundChecks.runBatch(app, PersistableBundle().apply { putBoolean(second, true) }) {
                throw IncompleteMemberships()
            }
            assertEquals(legacy, store.all)
            assertEquals(CheckResult.Incomplete, BackgroundChecks.diagnostics(b).result)
            assertEquals(42L, BackgroundChecks.diagnostics(b).successfulAt)
            BackgroundChecks.disable(b)
            assertTrue(BackgroundChecks.status(b).all.isEmpty())
            assertEquals(0L, BackgroundChecks.diagnostics(b).successfulAt)
        }
    }

    @Test fun reminderTapsAreBoundToAConfirmedLoginAndConsumedOnlyOnce() = withAccounts { app, a, b ->
        val accounts = AccountStore(app)
        val session = checkNotNull(accounts.session(b.accountKey).load())
        val todo = Todo("p".repeat(26), "c".repeat(26), 1, dueAt = 2)
        val store = b.getSharedPreferences("todos", Context.MODE_PRIVATE)
        store.edit().putString("post:${todo.postId}", todo.encode()).putString("sent:${todo.key}", "new")
            .putString("owner", session.backgroundOwner()).putString("self", session.userId).apply()
        assertEquals(b.accountKey, notificationAccount(app, null, todo.key))
        assertFalse(TodoReminders.acceptsTap(a, todo.key))
        assertNull(notificationAccount(app, todo.key, todo.key))
        val replacement = ServerSession(session.origin, "replacement").apply { identify(session.userId, session.username) }
        accounts.session(b.accountKey).save(replacement)
        assertNull(notificationAccount(app, null, todo.key))
        TodoReminders.rebind(b, replacement)
        assertEquals(b.accountKey, notificationAccount(app, null, todo.key))
        val todos = TodoReminders.open(b, replacement.backgroundOwner(), replacement.userId) { null }
        todos.openReminder(todo.key)
        assertEquals(todo, todos.editing)
        assertNull(notificationAccount(app, null, todo.key))
    }

    @Test fun intentsCarryOnlyOneTimeKeysAndPlainIntentsCannotSupplyChannels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val key = java.util.UUID.randomUUID().toString()
        val intent = BackgroundChecks.launch(context, key)
        assertNull(intent.data)
        assertEquals(1, intent.extras?.size())
        assertEquals(key, BackgroundChecks.tap(intent))
        val forged = Intent(intent.action).putExtra("channel_id", "a".repeat(26))
        assertNull(BackgroundChecks.tap(forged))
        assertNull(BackgroundChecks.tap(Intent(Intent.ACTION_MAIN)))
        assertNull(BackgroundChecks.destination(context, key))
    }

    @Test fun periodicWorkIsOptionalNetworkBoundAndCancelledWhenDisabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".debug") && BackgroundChecks.allowed(context))
        assumeTrue(!BackgroundChecks.enabled(context) && SessionStore(context).load() == null)
        val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
        fun jobs() = scheduler.allPendingJobs.filter { it.service.className == UnreadJobService::class.java.name }
        assertTrue(jobs().isEmpty())
        try {
            assertTrue(BackgroundChecks.enable(context))
            val job = jobs().single { it.isPeriodic }
            assertTrue(job.isPersisted)
            assertEquals(900000L, job.intervalMillis)
            @Suppress("DEPRECATION")
            assertEquals(JobInfo.NETWORK_TYPE_ANY, job.networkType)
            assertEquals(setOf("generation"), job.extras.keySet())
            assertTrue(BackgroundChecks.enabled(context))
            assertTrue(BackgroundChecks.diagnostics(context).scheduled)
            val alerts = NotificationOptions(mentions = false, quiet = true, start = 990)
            assertTrue(BackgroundChecks.update(context, alerts))
            assertEquals(alerts, BackgroundChecks.options(context))
            val prefs = BackgroundChecks.prefs(context)
            val key = java.util.UUID.randomUUID().toString()
            val snapshot = encodeBackgroundUnread(listOf(BackgroundUnread("d".repeat(26), 100, 2, 0)))
            prefs.edit().putString("one_time", key).putString("destination", snapshot)
                .putString("snapshot", snapshot).putString("owner", "owner").putLong("last", 42L).apply()
            val policy = alerts.copy(intervalMinutes = 60)
            for (interval in listOf(30, 60)) {
                assertTrue(BackgroundChecks.update(context, alerts.copy(intervalMinutes = interval)))
                val replacement = jobs().single { it.isPeriodic }
                assertTrue(replacement.isPersisted)
                assertEquals(job.id, replacement.id)
                assertEquals(job.extras.getString("generation"), replacement.extras.getString("generation"))
                assertEquals(interval * 60_000L, replacement.intervalMillis)
                assertEquals(snapshot, prefs.getString("snapshot", null))
                assertEquals("owner", prefs.getString("owner", null))
                assertEquals(snapshot, prefs.getString("destination", null))
                assertEquals(42L, BackgroundChecks.diagnostics(context).successfulAt)
                assertTrue(BackgroundChecks.diagnostics(context).scheduled)
            }
            assertFalse(BackgroundChecks.consume(context, java.util.UUID.randomUUID().toString()))
            assertTrue(BackgroundChecks.consume(context, key))
            assertFalse(BackgroundChecks.consume(context, key))
            prefs.edit().putString("one_time", key).apply()
            BackgroundChecks.disable(context, keepOptions = true)
            assertEquals(policy, BackgroundChecks.options(context))
            assertFalse(BackgroundChecks.consume(context, key))
            assertFalse(BackgroundChecks.update(context, alerts))
            assertFalse(BackgroundChecks.checkNow(context))
            assertTrue(BackgroundChecks.enable(context))
            assertEquals(policy, BackgroundChecks.options(context))
            assertEquals(3_600_000L, jobs().single { it.isPeriodic }.intervalMillis)
            assertFalse(prefs.contains("snapshot"))
            assertFalse(BackgroundChecks.consume(context, key))
        } finally {
            BackgroundChecks.disable(context)
        }
        assertFalse(BackgroundChecks.enabled(context))
        assertFalse(BackgroundChecks.diagnostics(context).scheduled)
        assertEquals(NotificationOptions(), BackgroundChecks.options(context))
        assertTrue(jobs().isEmpty())
    }

    @Test fun openAppSkipsOnlyScheduledChecksWithAValidSnapshot() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".debug") && BackgroundChecks.allowed(context))
        assumeTrue(!BackgroundChecks.enabled(context) && SessionStore(context).load() == null)
        val prefs = BackgroundChecks.prefs(context)
        val generation = java.util.UUID.randomUUID().toString()
        val session = ServerSession("https://background.example.invalid", "synthetic")
        val previous = BackgroundUnread("d".repeat(26), 5, 0, 0, 10)
        var requests = 0
        var current = previous
        suspend fun runCheck(initial: Boolean = false, manual: Boolean = false) {
            BackgroundChecks.check(context, generation, initial, manual, { session }) {
                requests++
                listOf(current)
            }
        }
        try {
            prefs.edit().clear().putString("generation", generation).apply()
            BackgroundChecks.foreground(context, true)
            runCheck(initial = true)
            assertEquals(1, requests)
            assertEquals(CheckResult.Baseline, BackgroundChecks.diagnostics(context).result)
            val snapshot = prefs.getString("snapshot", null)
            BackgroundChecks.status(context).edit().putLong("last", 42L).apply()
            current = previous.copy(direct = 3)
            runCheck()
            assertEquals(1, requests)
            assertEquals(CheckResult.Foreground, BackgroundChecks.diagnostics(context).result)
            assertEquals(snapshot, prefs.getString("snapshot", null))
            assertEquals(42L, BackgroundChecks.diagnostics(context).successfulAt)

            val minute = java.time.LocalTime.now().toSecondOfDay() / 60
            val quiet = NotificationOptions(quiet = true, start = (minute + 1380) % 1440, end = (minute + 60) % 1440)
            assertTrue(BackgroundChecks.update(context, quiet))
            runCheck()
            assertEquals(1, requests)
            assertEquals(CheckResult.Quiet, BackgroundChecks.diagnostics(context).result)

            // An explicit refresh in the open app must update the baseline silently.
            runCheck(initial = true, manual = true)
            assertEquals(2, requests)
            assertEquals(listOf(current), decodeBackgroundUnread(prefs.getString("snapshot", null)))
            assertFalse(prefs.contains("one_time"))
            assertTrue(BackgroundChecks.update(context, NotificationOptions()))
            BackgroundChecks.foreground(context, false)
            BackgroundChecks.status(context).edit().putLong("last", 42L).apply()
            runCheck()
            assertEquals(3, requests)
            assertFalse(prefs.contains("one_time"))

            BackgroundChecks.foreground(context, true)
            for (invalid in listOf("[]", "broken")) {
                prefs.edit().putString("snapshot", invalid).apply()
                runCheck()
                assertEquals(CheckResult.Baseline, BackgroundChecks.diagnostics(context).result)
            }
            prefs.edit().putString("owner", "another").apply()
            runCheck()
            assertEquals(6, requests)
            assertEquals(session.backgroundOwner(), prefs.getString("owner", null))
            assertFalse(prefs.contains("one_time"))
        } finally {
            BackgroundChecks.foreground(context, false)
            BackgroundChecks.disable(context)
        }
    }

    @Test fun foregroundRebasesPartialReadsAndPreservesSuppressedCountsAcrossSettingsChanges() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".debug") && BackgroundChecks.allowed(context))
        assumeTrue(!BackgroundChecks.enabled(context) && SessionStore(context).load() == null)
        val prefs = BackgroundChecks.prefs(context)
        val generation = java.util.UUID.randomUUID().toString()
        val session = ServerSession("https://background.example.invalid", "synthetic")
        val dm = BackgroundUnread("d".repeat(26), 10, 5, 0, 20)
        val room = BackgroundUnread("r".repeat(26), 10, 0, 1, 20)
        fun snapshot() = decodeBackgroundUnread(prefs.getString("snapshot", null))
        suspend fun scheduled(row: BackgroundUnread) {
            BackgroundChecks.status(context).edit().putLong("last", 42L).apply()
            BackgroundChecks.check(context, generation, initial = false, manual = false, load = { session }) {
                listOf(row)
            }
            assertEquals(CheckResult.Updated, BackgroundChecks.diagnostics(context).result)
            assertEquals(listOf(row), snapshot())
            assertFalse(prefs.contains("one_time"))
        }
        try {
            prefs.edit().clear().putString("generation", generation).putString("owner", session.backgroundOwner())
                .putString("snapshot", encodeBackgroundUnread(listOf(dm))).apply()
            BackgroundChecks.foreground(context, true)
            val read = dm.copy(lastViewedAt = 18, direct = 1)
            scheduled(read)
            val next = read.copy(direct = 2, lastUpdateAt = 25)
            assertEquals(BackgroundDelta(direct = 1), backgroundDelta(snapshot(), listOf(next)))

            // Enabling a category or unmuting it must not replay an increase already observed.
            assertTrue(BackgroundChecks.update(context, NotificationOptions(mentions = false)))
            scheduled(room)
            scheduled(room.copy(mentions = 2, muted = true))
            scheduled(room.copy(mentions = 3, muted = true))
            assertTrue(BackgroundChecks.update(context, NotificationOptions()))
            BackgroundChecks.foreground(context, false)
            scheduled(room.copy(mentions = 3))
        } finally {
            BackgroundChecks.foreground(context, false)
            BackgroundChecks.disable(context)
        }
    }
}
