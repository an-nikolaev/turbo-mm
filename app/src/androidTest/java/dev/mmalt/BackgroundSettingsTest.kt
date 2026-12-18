package dev.mmalt

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class BackgroundSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun categorySwitchesQuietHoursAndDiagnosticsAreAvailableOnlyAfterOptIn() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".debug") && BackgroundChecks.allowed(context))
        assumeTrue(!BackgroundChecks.enabled(context) && SessionStore(context).load() == null)
        try {
            BackgroundChecks.disable(context)
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    Column { BackgroundSettings() }
                }
            }
            compose.onNodeWithTag("notification-options").assertDoesNotExist()
            compose.onNodeWithTag("background-checks").performClick().assertIsOn()
            compose.onNodeWithTag("notification-options").performClick()
            compose.onNodeWithTag("notice-interval-15").assertTextEquals("15 min")
            compose.onNodeWithTag("notice-interval-30").performClick()
            assertEquals(30, BackgroundChecks.options(context).intervalMinutes)
            compose.onNodeWithTag("notice-interval-60").performClick()
            compose.onNodeWithTag("notice-mentions").performClick().assertIsOff()
            compose.onNodeWithTag("notice-direct").assertIsOn().assertIsNotEnabled()
            compose.onNodeWithTag("quiet-start").assertDoesNotExist()
            compose.onNodeWithTag("notice-quiet").performScrollTo().performClick().assertIsOn()
            compose.onNodeWithTag("quiet-start").assertTextContains("22:00", substring = true)
            compose.onNodeWithTag("quiet-end").assertTextContains("08:00", substring = true)
            compose.onNodeWithTag("notice-status").assertExists()
            compose.onNodeWithTag("notice-check").assertIsEnabled()
            compose.onNodeWithTag("notice-done").performClick()
            assertEquals(NotificationOptions(mentions = false, quiet = true, intervalMinutes = 60),
                BackgroundChecks.options(context))
            compose.onNodeWithTag("background-checks").assertTextContains("60 minutes", substring = true)
            compose.onNodeWithTag("background-checks").performClick().assertIsOff()
            compose.onNodeWithTag("notification-options").assertDoesNotExist()
        } finally {
            BackgroundChecks.disable(context)
        }
    }

    @Test fun checksRequireOptInAndPermissionDenialLeavesThemOff() {
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(!BackgroundChecks.enabled(context))
        assumeTrue(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED)
        var requests = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
                ) {
                    requests++
                    assertEquals(ActivityResultContracts.RequestPermission::class.java, contract.javaClass)
                    assertEquals(Manifest.permission.POST_NOTIFICATIONS, input)
                    dispatchResult(requestCode, false)
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalStrings provides UiStrings.English) {
                Column { BackgroundSettings() }
            }
        }
        val toggle = compose.onNodeWithTag("background-checks")
        toggle.assertIsOff().assertTextContains("15 minutes", substring = true)
        compose.onNodeWithTag("notification-settings").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, requests) }
        toggle.performClick()
        toggle.assertIsOff().assertIsEnabled()
        compose.onNodeWithTag("notification-settings").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, requests)
            assertFalse(BackgroundChecks.enabled(context))
        }
    }
}
