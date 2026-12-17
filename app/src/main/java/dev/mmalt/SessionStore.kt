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
        if ('\n' in record) return@synchronized ServerSession(record.substringBefore('\n'), record.substringAfter('\n'))
        // Never associate an unbound token from a prior install with a user-entered host.
        val original = parseOrigin(legacyOrigin) ?: return@synchronized null
        ServerSession(original, record).also(::save)
    }

    override fun save(session: ServerSession) = synchronized(fileLock) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
        val iv = cipher.iv
        check(iv.size == IV_BYTES)
        val record = session.origin + "\n" + session.token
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
