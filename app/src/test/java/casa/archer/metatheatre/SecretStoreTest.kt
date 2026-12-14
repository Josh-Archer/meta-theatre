package casa.archer.metatheatre

import android.content.SharedPreferences
import android.security.keystore.KeyProperties
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecretStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs: SharedPreferences get() = context.getSharedPreferences("theatre", 0)
    private val plexSecret = "synthetic-plex-token"
    private val jellyfinSecret = "synthetic-jellyfin-token"

    @Before fun prepare() {
        FakeAndroidKeyStore.recover()
        FakeAndroidKeyStore.loseAllKeys()
        prefs.edit().clear().commit()
    }
    @After fun restore() {
        FakeAndroidKeyStore.recover()
        FakeAndroidKeyStore.install()
    }

    private fun session(token: String = jellyfinSecret, deviceId: String) = JellyfinSession(
        serverUrl = "http://jellyfin.test:8096",
        accessToken = token,
        userId = "user-1",
        userName = "Synthetic",
        serverId = "server-1",
        deviceId = deviceId,
    )

    private fun assertNothingOnDiskContains(secret: String) {
        prefs.all.forEach { (key, value) -> assertFalse("$key holds the secret", value.toString().contains(secret)) }
    }

    @Test fun cipherRoundTripsAndNeverRepeatsOrExposesThePlainText() {
        val cipher = KeystoreSecretCipher()
        val first = cipher.encrypt(plexSecret)
        val second = cipher.encrypt(plexSecret)
        assertTrue(first.startsWith("v1:"))
        assertNotEquals("a fresh IV per write", first, second)
        assertFalse(first.contains(plexSecret))
        assertFalse(String(Base64.getDecoder().decode(first.removePrefix("v1:")), Charsets.ISO_8859_1).contains(plexSecret))
        assertEquals(plexSecret, cipher.decrypt(first))
        assertEquals(plexSecret, KeystoreSecretCipher().decrypt(second))
        assertEquals("", cipher.decrypt(cipher.encrypt("")))
    }

    @Test fun keyIsAes256GcmHeldInTheKeystoreWithoutUserAuthentication() {
        KeystoreSecretCipher().encrypt(plexSecret)
        val spec = checkNotNull(FakeAndroidKeyStore.lastSpec)
        assertEquals(KeystoreSecretCipher.KEY_ALIAS, spec.keystoreAlias)
        assertEquals(256, spec.keySize)
        assertEquals(listOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes.toList())
        assertEquals(listOf(KeyProperties.ENCRYPTION_PADDING_NONE), spec.encryptionPaddings.toList())
        assertEquals(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, spec.purposes)
        assertTrue(spec.isRandomizedEncryptionRequired)
        assertFalse(spec.isUserAuthenticationRequired)
    }

    @Test fun cipherRejectsTamperedForeignAndOrphanedValues() {
        val cipher = KeystoreSecretCipher()
        val stored = cipher.encrypt(plexSecret)
        val bytes = Base64.getDecoder().decode(stored.removePrefix("v1:"))
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        assertNull(cipher.decrypt("v1:" + Base64.getEncoder().encodeToString(bytes)))
        assertNull(cipher.decrypt(plexSecret))
        assertNull(cipher.decrypt("v1:not base64!"))
        assertNull(cipher.decrypt("v1:"))
        assertNull(cipher.decrypt("v1:" + Base64.getEncoder().encodeToString(ByteArray(12))))
        FakeAndroidKeyStore.loseAllKeys()
        assertNull("no key", cipher.decrypt(stored))
        cipher.encrypt("other")
        assertNull("a different key", cipher.decrypt(stored))
    }

    @Test fun plexTokenIsStoredWrappedAndSurvivesANewClient() {
        PlexClient(context).token = plexSecret
        assertNothingOnDiskContains(plexSecret)
        assertFalse(prefs.contains("auth_token"))
        assertTrue(prefs.getString("auth_token_enc", "")!!.startsWith("v1:"))
        assertEquals(plexSecret, PlexClient(context).token)
    }

    @Test fun plexPlainTextTokenFromAnOlderBuildIsMigratedOnFirstRead() {
        prefs.edit().putString("auth_token", plexSecret).putString("client_id", "device-1").commit()
        val client = PlexClient(context)
        assertEquals(plexSecret, client.token)
        assertFalse(prefs.contains("auth_token"))
        assertNothingOnDiskContains(plexSecret)
        assertEquals(plexSecret, KeystoreSecretCipher().decrypt(prefs.getString("auth_token_enc", null)!!))
        assertEquals("device-1", client.clientId)
        assertEquals(plexSecret, client.token)
        assertEquals(plexSecret, PlexClient(context).token)
    }

    @Test fun plexSignOutRemovesTheWrappedAndAnyPlainToken() {
        val client = PlexClient(context).apply { token = plexSecret }
        prefs.edit().putString("auth_token", plexSecret).commit()
        client.clearToken()
        assertFalse(prefs.contains("auth_token"))
        assertFalse(prefs.contains("auth_token_enc"))
        assertNull(client.token)
        client.token = plexSecret
        client.token = null
        assertFalse(prefs.contains("auth_token_enc"))
        assertNull(PlexClient(context).token)
    }

    @Test fun plexTokenThatCanNoLongerBeDecryptedIsClearedSoTheAppShowsSignIn() {
        val client = PlexClient(context).apply { token = plexSecret }
        assertEquals(plexSecret, client.token)
        FakeAndroidKeyStore.loseAllKeys()
        assertNull(PlexClient(context).token)
        assertFalse(prefs.contains("auth_token_enc"))
        assertNull("the cached copy does not outlive the stored one", client.token)
        client.token = "synthetic-relinked-token"
        assertEquals("synthetic-relinked-token", PlexClient(context).token)
    }

    @Test fun plexTokenIsNotSavedInPlainTextWhenTheKeystoreIsUnavailable() {
        val client = PlexClient(context)
        FakeAndroidKeyStore.uninstall()
        assertThrows(IllegalStateException::class.java) { client.token = plexSecret }
        assertNothingOnDiskContains(plexSecret)
    }

    @Test fun plexMigrationKeepsTheSessionUntilTheKeystoreWorks() {
        prefs.edit().putString("auth_token", plexSecret).commit()
        FakeAndroidKeyStore.uninstall()
        assertEquals(plexSecret, PlexClient(context).token)
        assertEquals(plexSecret, prefs.getString("auth_token", null))
        FakeAndroidKeyStore.install()
        assertEquals(plexSecret, PlexClient(context).token)
        assertNothingOnDiskContains(plexSecret)
    }

    @Test fun jellyfinTokenIsStoredWrappedAndTheRestOfTheSessionStaysReadable() {
        val store = PrefsJellyfinSessionStore(context)
        val saved = session(deviceId = store.deviceId)
        store.save(saved)
        assertNothingOnDiskContains(jellyfinSecret)
        assertFalse(prefs.contains("jellyfin_token"))
        assertEquals("http://jellyfin.test:8096", prefs.getString("jellyfin_server_url", null))
        assertEquals("user-1", prefs.getString("jellyfin_user_id", null))
        assertEquals(saved, PrefsJellyfinSessionStore(context).load())
    }

    @Test fun jellyfinPlainTextTokenFromAnOlderBuildIsMigratedOnFirstRead() {
        prefs.edit()
            .putString("jellyfin_device_id", "device-1")
            .putString("jellyfin_server_url", "http://jellyfin.test:8096")
            .putString("jellyfin_token", jellyfinSecret)
            .putString("jellyfin_user_id", "user-1")
            .putString("jellyfin_user_name", "Synthetic")
            .putString("jellyfin_server_id", "server-1")
            .putString("jellyfin_session_device", "device-1")
            .commit()
        val client = JellyfinClient(context, JellyfinTransport { error("no request expected") })
        assertTrue(client.isSignedIn)
        assertEquals(session(deviceId = "device-1"), client.session)
        assertFalse(prefs.contains("jellyfin_token"))
        assertNothingOnDiskContains(jellyfinSecret)
        assertEquals(session(deviceId = "device-1"), PrefsJellyfinSessionStore(context).load())
    }

    @Test fun jellyfinSessionThatCanNoLongerBeDecryptedIsClearedSoTheAppShowsSignIn() {
        val store = PrefsJellyfinSessionStore(context)
        store.save(session(deviceId = store.deviceId))
        FakeAndroidKeyStore.loseAllKeys()
        val client = JellyfinClient(context, JellyfinTransport { error("no request expected") })
        assertFalse(client.isSignedIn)
        assertNull(client.session)
        assertEquals(setOf("jellyfin_device_id"), prefs.all.keys.filter { it.startsWith("jellyfin_") }.toSet())
        assertEquals("the device identity is kept", store.deviceId, client.deviceId)
    }

    @Test fun jellyfinSignOutRemovesTheWrappedAndAnyPlainToken() {
        val store = PrefsJellyfinSessionStore(context)
        store.save(session(deviceId = store.deviceId))
        prefs.edit().putString("jellyfin_token", jellyfinSecret).commit()
        store.clear()
        assertFalse(prefs.contains("jellyfin_token"))
        assertFalse(prefs.contains("jellyfin_token_enc"))
        assertNull(store.load())
    }

    private val transientFailures: List<Pair<String, () -> Unit>> = listOf(
        "IOException from KeyStore.load" to { FakeAndroidKeyStore.loadFailure = java.io.IOException("keystore2 busy") },
        "ProviderException from KeyStore.load" to {
            FakeAndroidKeyStore.loadFailure = java.security.ProviderException("Keystore operation failed")
        },
        "UnrecoverableKeyException from getKey" to {
            FakeAndroidKeyStore.getKeyFailure = java.security.UnrecoverableKeyException("Failed to obtain information about key")
        },
        "KeyStoreException from getKey" to {
            FakeAndroidKeyStore.getKeyFailure = java.security.KeyStoreException("System error")
        },
    )

    @Test fun cipherReportsATransientKeystoreFailureInsteadOfALostSecret() {
        val cipher = KeystoreSecretCipher()
        val stored = cipher.encrypt(plexSecret)
        for ((name, fail) in transientFailures) {
            fail()
            assertThrows(name, SecretUnavailableException::class.java) { cipher.decrypt(stored) }
            FakeAndroidKeyStore.recover()
            assertEquals(name, plexSecret, cipher.decrypt(stored))
        }
        FakeAndroidKeyStore.loadFailure = java.io.IOException("keystore2 busy")
        assertThrows("encrypt maps IOException too", IllegalStateException::class.java) { cipher.encrypt(plexSecret) }
    }

    @Test fun plexTokenSurvivesATransientKeystoreFailure() {
        PlexClient(context).token = plexSecret
        val wrapped = prefs.getString("auth_token_enc", null)
        for ((name, fail) in transientFailures) {
            fail()
            assertNull("$name: signed out for this read only", PlexClient(context).token)
            assertEquals("$name: the stored token is kept", wrapped, prefs.getString("auth_token_enc", null))
            FakeAndroidKeyStore.recover()
            assertEquals(name, plexSecret, PlexClient(context).token)
        }
    }

    @Test fun secretPrefKeepsTheValueWhenTheCipherIsOnlyUnavailable() {
        val cipher = object : SecretCipher {
            var available = false
            override fun encrypt(plain: String) = "v1:$plain"
            override fun decrypt(stored: String): String? =
                if (available) stored.removePrefix("v1:") else throw SecretUnavailableException(java.security.ProviderException("busy"))
        }
        prefs.edit().putString("k", "v1:value").commit()
        val pref = SecretPref(prefs, cipher, "k", "legacy-k")
        assertNull(pref.read())
        assertTrue(pref.isStored())
        assertEquals("v1:value", prefs.getString("k", null))
        cipher.available = true
        assertEquals("value", pref.read())
    }

    @Test fun jellyfinSessionSurvivesATransientKeystoreFailure() {
        val store = PrefsJellyfinSessionStore(context)
        val saved = session(deviceId = store.deviceId)
        store.save(saved)
        val before = prefs.all.filterKeys { it.startsWith("jellyfin_") }
        for ((name, fail) in transientFailures) {
            fail()
            val client = JellyfinClient(context, JellyfinTransport { error("no request expected") })
            assertFalse(name, client.isSignedIn)
            assertEquals("$name: server, user and token are all kept", before, prefs.all.filterKeys { it.startsWith("jellyfin_") })
            FakeAndroidKeyStore.recover()
            assertEquals(name, saved, PrefsJellyfinSessionStore(context).load())
        }
    }
}
