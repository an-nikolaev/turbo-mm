package dev.mmalt

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ReleaseUpdatesTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val bytes = UUID.randomUUID().toString().toByteArray()
    private val release = PublicRelease("9.0.0", "v9.0.0", bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).releaseHash())
    private val cached = File(context.cacheDir, "updates/${release.digest}.apk")
    private val downloads = AtomicInteger()
    private val checks = AtomicInteger()
    @Volatile private var granted = false

    // Capture the real contracts' intents, but never open Settings, the picker or the installer.
    private val launches = CopyOnWriteArrayList<Pair<Int, Intent>>()
    private val owner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                launches += requestCode to contract.createIntent(context, input)
            }
        }
    }

    @After fun cleanUp() { cached.delete() }

    private fun beginInstall(rejectSignatureAt: Int? = null, saveOnly: Boolean = false): StateRestorationTester {
        val apk = ReleaseApk(
            permitted = { granted },
            download = { item, file, progress ->
                downloads.incrementAndGet()
                file.outputStream().use { copyRelease(bytes.inputStream(), it, item, progress) }
            },
            verify = { _, _, _ -> require(checks.incrementAndGet() != rejectSignatureAt) },
        )
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalStrings provides UiStrings.English) {
                ReleaseUpdates(apk = apk) { release }
            }
        }
        compose.onNodeWithTag("release-check").performClick()
        compose.onNodeWithTag(if (saveOnly) "release-save" else "release-download").performClick()
        return restoration
    }

    private fun launched(index: Int, action: String): Intent {
        compose.waitUntil(5_000) { launches.size > index }
        assertEquals(index + 1, launches.size)
        return launches[index].second.also { assertEquals(action, it.action) }
    }

    private fun cancel(index: Int) = compose.runOnIdle {
        assertTrue(owner.activityResultRegistry.dispatchResult(launches[index].first, Activity.RESULT_CANCELED, null))
    }

    private fun assertPermissionRequest(index: Int) {
        val intent = launched(index, Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
        assertEquals("package:${context.packageName}", intent.dataString)
        assertTrue(cached.isFile)
    }

    private fun assertInstaller(index: Int) {
        val intent = launched(index, Intent.ACTION_VIEW)
        val uri = requireNotNull(intent.data)
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.attachments", uri.authority)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertArrayEquals(bytes, requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() })
        assertEquals(1, downloads.get())
    }

    private fun assertRejected(expectedLaunches: Int) {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("release-failed").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(expectedLaunches, launches.size)
        assertEquals(1, downloads.get())
        assertFalse(cached.exists())
    }

    @Test fun permittedInstallerReceivesOnlyTheVerifiedReadOnlyContentUri() {
        granted = true
        beginInstall()
        assertInstaller(0)
        assertEquals(1, checks.get())
    }

    @Test fun restoredPermissionRequestRechecksAccessEvenWhenSettingsReturnsCancelled() {
        val restoration = beginInstall()
        assertPermissionRequest(0)
        restoration.emulateSavedInstanceStateRestore()
        granted = true
        cancel(0)
        assertInstaller(1)
        assertEquals(2, checks.get())
    }

    @Test fun denialAllowsSavingThenExplicitRetryWithoutAnotherDownload() {
        beginInstall()
        assertPermissionRequest(0)
        cancel(0)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("release-save").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, launches.size)
        compose.onNodeWithTag("release-save").assertIsEnabled().performClick()
        val save = launched(1, Intent.ACTION_CREATE_DOCUMENT)
        assertEquals("application/vnd.android.package-archive", save.type)
        assertEquals(release.name, save.getStringExtra(Intent.EXTRA_TITLE))
        cancel(1)
        compose.onNodeWithTag("release-download").assertIsEnabled().performClick()
        assertPermissionRequest(2)
        granted = true
        cancel(2)
        assertInstaller(3)
    }

    @Test fun savingDirectlyCopiesTheVerifiedBytesWithoutRequestingPermission() {
        val restoration = beginInstall(saveOnly = true)
        launched(0, Intent.ACTION_CREATE_DOCUMENT)
        restoration.emulateSavedInstanceStateRestore()
        val export = File.createTempFile("export-", ".apk", File(context.cacheDir, "picker-fixtures").apply { mkdirs() })
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.pickerfixtures", export)
            compose.runOnIdle {
                val result = Intent().setData(uri)
                assertTrue(owner.activityResultRegistry.dispatchResult(launches.first().first, Activity.RESULT_OK, result))
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("release-save").fetchSemanticsNodes().isNotEmpty() }
            assertArrayEquals(bytes, export.readBytes())
            assertEquals(1, launches.size)
            assertEquals(1, downloads.get())
            assertEquals(2, checks.get())
        } finally { export.delete() }
    }

    @Test fun savingRejectsPrivateDestinationBeforeOpeningOrTruncatingIt() {
        beginInstall(saveOnly = true)
        launched(0, Intent.ACTION_CREATE_DOCUMENT)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", cached)
        compose.runOnIdle {
            assertTrue(owner.activityResultRegistry.dispatchResult(launches.first().first,
                Activity.RESULT_OK, Intent().setData(uri)))
        }
        compose.waitUntil(5000) { compose.onAllNodesWithTag("release-failed").fetchSemanticsNodes().isNotEmpty() }
        assertArrayEquals(bytes, cached.readBytes())
        assertEquals(1, checks.get())
    }

    @Test fun badSignaturePreventsEvenRequestingPermission() {
        beginInstall(rejectSignatureAt = 1)
        assertRejected(0)
        assertEquals(1, checks.get())
    }

    @Test fun changedSignatureCheckAfterSettingsPreventsInstallation() {
        beginInstall(rejectSignatureAt = 2)
        assertPermissionRequest(0)
        granted = true
        cancel(0)
        assertRejected(1)
        assertEquals(2, checks.get())
    }

    @Test fun sameSizeTamperingInSettingsFailsBeforeTheSecondSignatureCheck() {
        beginInstall()
        assertPermissionRequest(0)
        cached.writeBytes(bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() })
        granted = true
        cancel(0)
        assertRejected(1)
        assertEquals(1, checks.get())
    }

    @Test fun explicitCheckHandlesEmptyRepositoryThenOffersNewerApk() {
        var calls = 0
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                ReleaseUpdates {
                    when (++calls) {
                        1 -> null
                        2 -> error("No connection")
                        else -> PublicRelease("1.0.0", "v1.0.0", 10, "1".repeat(64))
                    }
                }
            }
        }
        compose.runOnIdle { assertEquals(0, calls) }
        val check = compose.onNodeWithTag("release-check")
        check.performClick()
        compose.onNodeWithText("No public releases found").assertIsDisplayed()
        check.performClick()
        compose.onNodeWithText("Could not check for updates").assertIsDisplayed()
        check.performClick()
        compose.onNodeWithTag("release-download").assertIsDisplayed()
        assertEquals(3, calls)
    }
}
