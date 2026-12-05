package dev.openvalet.glasses.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.glassesTokenStore: DataStore<Preferences> by preferencesDataStore(name = "glasses_token")

/**
 * The adapter bearer token, encrypted with an AndroidKeyStore AES-256-GCM key (`glasses_token_key`).
 * IV and ciphertext live in DataStore `glasses_token`. The token is never logged.
 */
class TokenStore(context: Context) {
    private val store = context.applicationContext.glassesTokenStore
    private val mutex = Mutex()
    @Volatile private var cached: String? = null
    @Volatile private var loaded = false

    /** The token if it has been loaded or saved in this process. Non-blocking (OkHttp threads). */
    fun current(): String? = cached

    suspend fun load(): String? {
        if (loaded) return cached
        return mutex.withLock {
            if (!loaded) {
                cached = readDecrypted()
                loaded = true
            }
            cached
        }
    }

    suspend fun save(token: String) = mutex.withLock {
        val (iv, ct) = withContext(Dispatchers.Default) { encrypt(token) }
        store.edit {
            it[IV] = iv
            it[CIPHERTEXT] = ct
        }
        cached = token
        loaded = true
    }

    suspend fun clear() = mutex.withLock {
        store.edit {
            it.remove(IV)
            it.remove(CIPHERTEXT)
        }
        cached = null
        loaded = true
    }

    private suspend fun readDecrypted(): String? {
        val prefs = store.data.first()
        val iv = prefs[IV] ?: return null
        val ct = prefs[CIPHERTEXT] ?: return null
        return withContext(Dispatchers.Default) {
            try {
                decrypt(iv, ct)
            } catch (e: Exception) {
                // Key lost (e.g. app data restored on another device): the user must pair again.
                null
            }
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(token: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        return b64(cipher.iv) to b64(ct)
    }

    private fun decrypt(iv: String, ct: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, unb64(iv)))
        return String(cipher.doFinal(unb64(ct)), Charsets.UTF_8)
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "glasses_token_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val IV = stringPreferencesKey("iv")
        val CIPHERTEXT = stringPreferencesKey("ciphertext")
    }
}
