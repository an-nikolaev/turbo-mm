package dev.mmalt

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class BackgroundJobTest {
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
            prefs.edit().putLong("last", 42L).apply()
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
            prefs.edit().putLong("last", 42L).apply()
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
            prefs.edit().putLong("last", 42L).apply()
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
