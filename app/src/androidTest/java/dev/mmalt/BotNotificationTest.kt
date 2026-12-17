package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File

class BotNotificationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun dayNotifications() = verify(false)
    @Test fun nightNotifications() = verify(true)

    private fun verify(dark: Boolean) {
        fun notification(name: String, card: JSONObject): ChatPost {
            val props = JSONObject().put("from_webhook", "true").put("override_username", name)
                .put("attachments", JSONArray().put(card))
            return JSONObject().put("user_id", "u".repeat(26)).put("create_at", 10L)
                .put("props", props).put("message", "").put("reply_count", 2).toPost(name, "alerts")
        }
        val latency = "[Время ответа выросло до 2 секунд](https://example.org/latency)"
        val notice = "🚨 Приоритет повышен до **критического**"
        val details = "Проверьте последние изменения."
        val first = notification("monitor", JSONObject().put("color", "warning")
            .put("actions", JSONArray().put(BotAction("inspect", "Подробнее", "primary").encode()))
            .put("title", "Задержка ответа сервиса").put("text", latency))
        val second = notification("tracker", JSONObject().put("pretext", notice)
            .put("actions", JSONArray().put(BotAction("status", "Статус", select = true,
                options = listOf(BotOption("В работе", "active"), BotOption("Готово", "done"))).encode()))
            .put("title", "Медленная загрузка отчётов").put("title_link", "https://example.org/ticket/123")
            .put("text", details))
        listOf(latency, notice, details).forEach { readMarkdown(it) }
        val scheme = if (dark) Night else Day
        compose.setContent {
            MaterialTheme(colorScheme = scheme) {
                val scope = rememberCoroutineScope()
                val reader = remember { BotActionReader(scope, BotActionTransport { _, _, _ ->
                    error("Rendering must not invoke bot actions")
                }, expired = {}) }
                CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalBotActions provides reader) {
                    Column(Modifier.safeDrawingPadding()) {
                        Column(Modifier.fillMaxWidth().testTag("notifications").background(scheme.background)
                            .padding(horizontal = 16.dp, vertical = 12.dp)) {
                            PostRowContent(first, first.authorOverride, "09:00", false, onThread = {})
                            PostRowContent(second, second.authorOverride, "10:15", false, onThread = {})
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Attachment").assertDoesNotExist()
        compose.onAllNodesWithText("BOT").assertCountEquals(2)
        compose.onAllNodesWithTag("webhook-avatar").assertCountEquals(2)
        compose.onNodeWithText("Время ответа выросло до 2 секунд").assertIsDisplayed()
        compose.onNodeWithText("Медленная загрузка отчётов").assertIsDisplayed()
        compose.onNodeWithText(details).assertIsDisplayed()
        compose.onNodeWithText("Подробнее").assertIsEnabled()
        compose.onNodeWithText("Статус").assertIsEnabled()
        if (InstrumentationRegistry.getArguments().getString("captureCards") == "true") {
            val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                if (dark) "cards-night.png" else "cards-day.png")
            val bitmap = compose.onNodeWithTag("notifications").captureToImage().asAndroidBitmap()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
