package dev.mmalt

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SessionStoreTest {
    @Test
    fun encryptedSessionSurvivesReopeningAndCanBeCleared() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test-session-${UUID.randomUUID()}"
        val store = SessionStore(context, name)
        val token = "synthetic-token-for-storage-test"
        try {
            assertNull(store.load())
            val origin = "https://server.example.org:8443"
            store.save(ServerSession(origin, token))
            assertFalse(File(context.noBackupFilesDir, name).readText().contains(token))
            assertFalse(File(context.noBackupFilesDir, name).readText().contains(origin))
            val reopened = SessionStore(context, name)
            assertEquals(token, reopened.load()?.token)
            assertEquals(origin, reopened.load()?.origin)
            reopened.save(ServerSession("https://second.example.org", "replacement"))
            assertEquals("replacement", store.load()?.token)
            assertEquals("https://second.example.org", store.load()?.origin)
            val file = File(context.noBackupFilesDir, name)
            val bytes = file.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            file.writeBytes(bytes)
            assertTrue(runCatching { reopened.load() }.isFailure)
            reopened.clear()
            assertNull(store.load())
        } finally {
            store.clear()
        }
    }
}
