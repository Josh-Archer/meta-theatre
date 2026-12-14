package casa.archer.metatheatre

import android.app.Application
import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * In-memory stand-in for the `AndroidKeyStore` JCA provider, which Robolectric does not supply.
 * It serves the two services [KeystoreSecretCipher] asks for: the key store and the AES key
 * generator. Keys are ordinary AES keys, so the platform cipher does the real AES-GCM work.
 */
class FakeAndroidKeyStore private constructor() : Provider(NAME, 1.0, "Test stand-in for AndroidKeyStore") {
    private val held = ConcurrentHashMap<String, SecretKey>()

    init {
        putService(object : Service(this, "KeyStore", NAME, StoreSpi::class.java.name, null, null) {
            override fun newInstance(constructorParameter: Any?): Any = StoreSpi(held)
        })
        putService(object : Service(this, "KeyGenerator", "AES", GeneratorSpi::class.java.name, null, null) {
            override fun newInstance(constructorParameter: Any?): Any = GeneratorSpi(held)
        })
    }

    private class GeneratorSpi(private val keys: MutableMap<String, SecretKey>) : KeyGeneratorSpi() {
        private var spec: KeyGenParameterSpec? = null

        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            spec = params as KeyGenParameterSpec
            lastSpec = spec
        }
        override fun engineInit(random: SecureRandom?) = throw UnsupportedOperationException()
        override fun engineInit(keysize: Int, random: SecureRandom?) = throw UnsupportedOperationException()
        override fun engineGenerateKey(): SecretKey {
            val spec = checkNotNull(spec) { "init(KeyGenParameterSpec) was not called" }
            val bytes = ByteArray(spec.keySize / 8).also { SecureRandom().nextBytes(it) }
            return SecretKeySpec(bytes, "AES").also { keys[spec.keystoreAlias] = it }
        }
    }

    private class StoreSpi(private val keys: MutableMap<String, SecretKey>) : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? {
            getKeyFailure?.let { throw it }
            return keys[alias]
        }
        override fun engineContainsAlias(alias: String?): Boolean = keys.containsKey(alias)
        override fun engineDeleteEntry(alias: String?) { keys.remove(alias) }
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys)
        override fun engineSize(): Int = keys.size
        override fun engineIsKeyEntry(alias: String?): Boolean = keys.containsKey(alias)
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineLoad(stream: InputStream?, password: CharArray?) {
            loadFailure?.let { throw it }
        }
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) =
            throw UnsupportedOperationException()
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) =
            throw UnsupportedOperationException()
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) =
            throw UnsupportedOperationException()
    }

    companion object {
        const val NAME = "AndroidKeyStore"

        /** When set, every key store load throws it, as keystore2 can under load or right after boot. */
        @Volatile var loadFailure: Throwable? = null

        /** When set, every key lookup throws it; the keys themselves are kept. */
        @Volatile var getKeyFailure: Throwable? = null

        /** Ends any simulated transient failure. */
        fun recover() {
            loadFailure = null
            getKeyFailure = null
        }

        /** The spec the app last generated a key with, for asserting how the key is protected. */
        @Volatile var lastSpec: KeyGenParameterSpec? = null

        /**
         * `Security` is JVM-wide but each Robolectric sandbox (SDK level, graphics mode) loads its
         * own copy of this class and of `KeyGenParameterSpec`. A provider left by another sandbox
         * cannot accept this sandbox's spec, so it is replaced rather than reused.
         */
        fun install() {
            val current = Security.getProvider(NAME)
            if (current?.javaClass?.classLoader === FakeAndroidKeyStore::class.java.classLoader) return
            if (current != null) Security.removeProvider(NAME)
            Security.addProvider(FakeAndroidKeyStore())
        }

        /** Loses every key, as a factory reset or a restore onto another headset does. */
        fun loseAllKeys() {
            Security.removeProvider(NAME)
            Security.addProvider(FakeAndroidKeyStore())
        }

        /** Makes the provider unavailable, as a broken keystore daemon would. */
        fun uninstall() = Security.removeProvider(NAME)
    }
}

/** Named in `robolectric.properties`; gives every Robolectric test a working keystore. */
class KeystoreTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        FakeAndroidKeyStore.install()
    }
}
