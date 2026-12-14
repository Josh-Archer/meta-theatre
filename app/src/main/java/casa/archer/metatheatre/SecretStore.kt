package casa.archer.metatheatre

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Wraps a secret so that what reaches disk is useless without a key the app's files do not hold. */
interface SecretCipher {
    /** @throws IllegalStateException when the secret cannot be wrapped; nothing may be stored then. */
    fun encrypt(plain: String): String

    /**
     * Returns null when [stored] can never be unwrapped: wrong, lost or invalidated key, or a
     * damaged value.
     * @throws SecretUnavailableException when the keystore cannot be used right now; the stored
     * value may still be readable later and must be kept.
     */
    fun decrypt(stored: String): String?
}

/**
 * The keystore failed in a way that says nothing about the stored value, for example keystore2
 * being busy or not ready just after boot. Unlike a null from [SecretCipher.decrypt], this is no
 * reason to delete a sign-in.
 */
class SecretUnavailableException(cause: Throwable) :
    Exception("The device keystore is unavailable right now", cause)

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
    } catch (e: IOException) {
        throw IllegalStateException("The device keystore could not protect the sign-in", e)
    }

    override fun decrypt(stored: String): String? {
        if (!stored.startsWith(PREFIX)) return null
        val bytes = try {
            Base64.getDecoder().decode(stored.substring(PREFIX.length))
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (bytes.size <= IV_BYTES) return null
        return try {
            val key = key(createIfMissing = false) ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            // Damaged, or sealed under a key this keystore no longer holds.
            null
        } catch (e: KeyPermanentlyInvalidatedException) {
            null
        } catch (e: GeneralSecurityException) {
            throw SecretUnavailableException(e)
        } catch (e: ProviderException) {
            throw SecretUnavailableException(e)
        } catch (e: IOException) {
            throw SecretUnavailableException(e)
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
 * never absent from disk part-way through. A wrapped value that can never be unwrapped is
 * removed, and the caller sees a signed-out state. When the keystore is only unavailable for now,
 * the value is kept: that one read returns null and a later read tries again.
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
            val plain = try {
                cipher.decrypt(stored)
            } catch (e: SecretUnavailableException) {
                Log.w(TAG, "Stored sign-in $key cannot be read yet; keeping it", e)
                return null
            }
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

    /** True while a value (wrapped, or plain from an older build) is still stored. */
    fun isStored(): Boolean = prefs.contains(key) || prefs.contains(legacyKey)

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
