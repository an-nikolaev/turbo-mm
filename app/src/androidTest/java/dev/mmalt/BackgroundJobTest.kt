package dev.mmalt

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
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
            val policy = NotificationOptions(mentions = false, quiet = true, start = 990)
            BackgroundChecks.update(context, policy)
            assertEquals(policy, BackgroundChecks.options(context))
            val prefs = BackgroundChecks.prefs(context)
            val key = java.util.UUID.randomUUID().toString()
            prefs.edit().putString("one_time", key).apply()
            assertFalse(BackgroundChecks.consume(context, java.util.UUID.randomUUID().toString()))
            assertTrue(BackgroundChecks.consume(context, key))
            assertFalse(BackgroundChecks.consume(context, key))
            prefs.edit().putString("one_time", key).apply()
            BackgroundChecks.disable(context, keepOptions = true)
            assertEquals(policy, BackgroundChecks.options(context))
            assertFalse(BackgroundChecks.consume(context, key))
            assertFalse(BackgroundChecks.checkNow(context))
            assertTrue(BackgroundChecks.enable(context))
            assertEquals(policy, BackgroundChecks.options(context))
            assertFalse(BackgroundChecks.consume(context, key))
        } finally {
            BackgroundChecks.disable(context)
        }
        assertFalse(BackgroundChecks.enabled(context))
        assertFalse(BackgroundChecks.diagnostics(context).scheduled)
        assertEquals(NotificationOptions(), BackgroundChecks.options(context))
        assertTrue(jobs().isEmpty())
    }
}
