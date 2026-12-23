package dev.mmalt

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Avoid a generated toString() that might expose a credential in logs.
internal class ServerSession(val origin: String, val token: String) {
    var userId: String = ""
        private set
    var username: String = ""
        private set

    fun identify(id: String, name: String) {
        require(id.isNotBlank() && id.none { it.isISOControl() } && name.none { it.isISOControl() })
        require(userId.isEmpty() || userId == id)
        userId = id
        username = name
    }

    init {
        require(origin == parseOrigin(origin) && token.isNotBlank() && token.none { it.isISOControl() })
    }
}

internal interface Sessions {
    fun load(): ServerSession?
    fun save(session: ServerSession)
    fun clear()
}

/** Call serially on an IO dispatcher. The file contains only the IV, ciphertext and GCM tag. */
internal class SessionStore(context: Context, private val name: String = "session.v1") : Sessions {
    private val file = AtomicFile(File(context.noBackupFilesDir, name))
    private val legacyOrigin = context.getString(R.string.legacy_origin)
    private val keys by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    private fun readRecord(): String? {
        val bytes = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        val key = existingKey() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_BYTES))
        return cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES).decodeToString()
    }

    override fun load(): ServerSession? = synchronized(fileLock) {
        val record = readRecord() ?: return@synchronized null
        if ('\n' in record) {
            val fields = record.split('\n')
            require(fields.size == 2 || fields.size == 4)
            return@synchronized ServerSession(fields[0], fields[1]).also {
                if (fields.size == 4) it.identify(fields[2], fields[3])
            }
        }
        // Never associate an unbound token from a prior install with a user-entered host.
        val original = parseOrigin(legacyOrigin) ?: return@synchronized null
        ServerSession(original, record).also(::save)
    }

    override fun save(session: ServerSession) = synchronized(fileLock) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
        val iv = cipher.iv
        check(iv.size == IV_BYTES)
        val record = session.origin + "\n" + session.token +
            if (session.userId.isEmpty()) "" else "\n" + session.userId + "\n" + session.username
        val encrypted = cipher.doFinal(record.encodeToByteArray())
        val output = file.startWrite()
        try {
            output.write(iv)
            output.write(encrypted)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        // AtomicFile can report errors only in Logcat. Confirm persistence before showing success.
        check(readRecord() == record)
    }

    override fun clear(): Unit = synchronized(fileLock) {
        file.delete()
        if (keys.containsAlias(name)) keys.deleteEntry(name)
    }

    // Never let an in-flight label update save a token after the job revoked it.
    fun rememberIdentity(id: String, name: String): Unit = synchronized(fileLock) {
        val current = load() ?: return
        if (current.username == name && current.userId == id) return
        current.identify(id, name)
        save(current)
    }

    fun revoke(owner: String): Boolean = synchronized(fileLock) {
        if (load()?.backgroundOwner() != owner) return false
        clear()
        true
    }

    private fun existingKey() = keys.getKey(name, null) as SecretKey?

    private fun createKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    private companion object {
        // The background job and the login flow use separate instances of the same store.
        val fileLock = Any()
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
