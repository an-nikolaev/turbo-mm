package dev.mmalt

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TodoUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun restoreIsIndependentOfProcessAndLogoutInvalidatesStaleActions() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val test = base.getSharedPreferences("test-todos", Context.MODE_PRIVATE)
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int) = test
            override fun getSystemService(name: String): Any? = null
        }
        fun open(session: String = "first", owner: String = "one") =
            TodoReminders.open(context, session, owner) { null }
        val item = Todo("p".repeat(26), "c".repeat(26), 10, "Private note", 20)
        test.edit().clear().commit()
        try {
            open().save(item)
            val restored = open()
            assertEquals(item, restored.items[item.postId])
            assertTrue(open(owner = "second").items.isEmpty())
            restored.save(item.edit("stale", 0))
            assertTrue(open(owner = "second").items.isEmpty())
            open().save(item)
            val next = open("new session")
            assertTrue(next.items.isEmpty())
            next.save(item)
            TodoReminders.clear(context)
            next.save(item)
            assertTrue(test.all.isEmpty())
        } finally {
            test.edit().clear().commit()
        }
    }

    @Test fun addCompleteRestoreAndOpenLocalTaskWithoutCopyingTheMessage() {
        val post = ChatPost("p".repeat(26), "c".repeat(26), "u".repeat(26), "Synthetic private message", 1000L)
        val directory = Directory(listOf(ChatChannel(post.channelId, ChannelKind.Public, "Sample", 1L)))
        val todos = TodoController(emptyList(), { _, _ -> true }, { false })
        var link: ChatLink? = null
        compose.setContent {
            CompositionLocalProvider(LocalTodos provides todos, LocalStrings provides UiStrings.English,
                LocalChatLink provides { link = it }) {
                TodoMenuItem(post) {}
                TodoHost(directory)
            }
        }
        compose.onNodeWithTag("message-todo").performClick()
        compose.onNodeWithTag("todo-note").performTextInput("Read later")
        compose.onNodeWithTag("todo-save").performClick()
        compose.runOnIdle {
            assertEquals(1, todos.activeCount)
            assertFalse(todos.items.getValue(post.id).encode().contains(post.text))
            todos.showList()
        }
        compose.onNodeWithText("Read later").assertIsDisplayed()
        compose.onNodeWithTag("todo-check-${post.id}").performClick()
        compose.runOnIdle { assertEquals(0, todos.activeCount) }
        compose.onNodeWithTag("todos-done").performClick()
        compose.onNodeWithTag("todo-check-${post.id}").performClick()
        compose.onNodeWithText("Active · 1").performClick()
        compose.onNodeWithTag("todo-source-${post.id}").performClick()
        compose.runOnIdle {
            assertEquals(ChatLink.Post(post.id), link)
            assertFalse(todos.listVisible)
        }
    }
}
