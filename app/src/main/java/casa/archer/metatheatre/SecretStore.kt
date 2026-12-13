package casa.archer.metatheatre

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Wraps a secret so that what reaches disk is useless without a key the app's files do not hold. */
interface SecretCipher {
    /** @throws IllegalStateException when the secret cannot be wrapped; nothing may be stored then. */
    fun encrypt(plain: String): String

    /** Returns null when [stored] cannot be unwrapped: wrong or lost key, or a damaged value. */
    fun decrypt(stored: String): String?
}

/**
 * AES-256-GCM under a key that is generated inside the Android Keystore and never leaves it, so a
 * copy of `shared_prefs` (for example through `run-as` on a debuggable build) does not contain a
 * usable token. The key needs no user authentication: a headset has no lock screen to rely on.
 *
 * Stored form: `v1:` + Base64(12-byte IV || ciphertext and tag).
 */
internal class KeystoreSecretCipher(private val alias: String = KEY_ALIAS) : SecretCipher {
    override fun encrypt(plain: String): String = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(createIfMissing = true))
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        check(iv.size == IV_BYTES) { "Unexpected IV length" }
        PREFIX + Base64.getEncoder().encodeToString(iv + sealed)
    } catch (e: GeneralSecurityException) {
        throw IllegalStateException("The device keystore could not protect the sign-in", e)
    } catch (e: ProviderException) {
        throw IllegalStateException("The device keystore could not protect the sign-in", e)
    }

    override fun decrypt(stored: String): String? {
        if (!stored.startsWith(PREFIX)) return null
        return try {
            val bytes = Base64.getDecoder().decode(stored.substring(PREFIX.length))
            if (bytes.size <= IV_BYTES) return null
            val key = key(createIfMissing = false) ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: ProviderException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun key(createIfMissing: Boolean): SecretKey? = synchronized(LOCK) {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!createIfMissing) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generator.generateKey()
    }

    internal companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "theatre.account-tokens.v1"
        const val PREFIX = "v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private val LOCK = Any()
    }
}

/**
 * One secret in a SharedPreferences file, held only in wrapped form under [key].
 *
 * Builds before this class existed wrote the secret as plain text under [legacyKey]. The first
 * [read] wraps that value and removes the plain copy in the same `commit()`, so the secret is
 * never absent from disk part-way through. A wrapped value that can no longer be unwrapped is
 * removed, and the caller sees a signed-out state.
 */
internal class SecretPref(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher,
    private val key: String,
    private val legacyKey: String,
) {
    /** Last wrapped value read or written and its secret; tokens are read on every request. */
    @Volatile private var cached: Pair<String, String>? = null

    fun read(): String? {
        val stored = prefs.getString(key, null)
        if (stored != null) {
            cached?.let { (wrapped, plain) -> if (wrapped == stored) return plain }
            val plain = cipher.decrypt(stored)
            if (plain == null) {
                Log.w(TAG, "Stored sign-in $key can no longer be read; clearing it")
                cached = null
                prefs.edit().remove(key).remove(legacyKey).commit()
                return null
            }
            if (prefs.contains(legacyKey)) prefs.edit().remove(legacyKey).commit()
            cached = stored to plain
            return plain
        }
        val legacy = prefs.getString(legacyKey, null) ?: return null
        if (legacy.isBlank()) {
            prefs.edit().remove(legacyKey).commit()
            return null
        }
        // If the keystore is unavailable the sign-in is kept as it was and wrapped on a later read,
        // rather than signing the user out of an account they cannot then sign back in to.
        val wrapped = try {
            cipher.encrypt(legacy)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Could not protect the stored sign-in $legacyKey yet", e)
            return legacy
        }
        if (prefs.edit().putString(key, wrapped).remove(legacyKey).commit()) cached = wrapped to legacy
        return legacy
    }

    /** Adds the wrapped [value] to [editor] and drops any plain copy; the caller commits. */
    fun put(editor: SharedPreferences.Editor, value: String): SharedPreferences.Editor {
        val wrapped = cipher.encrypt(value)
        cached = wrapped to value
        return editor.putString(key, wrapped).remove(legacyKey)
    }

    fun remove(editor: SharedPreferences.Editor): SharedPreferences.Editor {
        cached = null
        return editor.remove(key).remove(legacyKey)
    }

    private companion object {
        const val TAG = "SecretStore"
    }
}
