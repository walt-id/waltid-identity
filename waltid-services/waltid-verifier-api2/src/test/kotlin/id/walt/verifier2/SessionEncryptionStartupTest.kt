package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.statics.RunConfiguration
import id.walt.commons.featureflag.FeatureManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * How the `session-encryption` feature reads its keys at start. Each test loads a real HOCON file through
 * [FeatureManager] and [ConfigManager], so that a key name that does not bind fails here.
 *
 * At start, `FeatureManager.load` ends the process with status 1 when a feature fails to enable. So a failed
 * [FeatureManager.enableFeature] here is a service that does not start.
 */
class SessionEncryptionStartupTest {

    private val keyHex = "3c".repeat(32)
    private val fallbackHex = "4d".repeat(32)
    private val value = "a session".encodeToByteArray()
    private val tempFiles = mutableListOf<Path>()

    @BeforeTest
    fun clear() {
        ConfigManager.preclear()
        FeatureManager.preclear()
        RunConfiguration.configArgs = emptyArray()
    }

    @AfterTest
    fun cleanup() {
        System.clearProperty("config.file.session-encryption")
        ConfigManager.preclear()
        FeatureManager.preclear()
        tempFiles.forEach { it.deleteIfExists() }
    }

    private fun enable(conf: String): Result<Boolean> = runBlocking {
        val file = Files.createTempFile("session-encryption", ".conf").also(tempFiles::add)
        Files.writeString(file, conf)
        System.setProperty("config.file.session-encryption", file.toString())
        FeatureManager.enableFeature(OSSVerifier2FeatureCatalog.sessionEncryptionFeature)
    }

    // --- What starts ---

    @Test
    fun `a valid key starts the service`() {
        assertTrue(enable("""encryptionKey = "$keyHex"""").isSuccess)
    }

    @Test
    fun `the feature encrypts under the encryptionKey from the file`() {
        enable("encryptionKey = \"$keyHex\"\nencryptionKeyFallbacks = \"$fallbackHex\"")
        val stored = configuredSessionValueCodec().encode("session-a", 0, value)

        assertContentEquals(value, AesGcmSessionValueCodec(SessionEncryptionKey.parse(keyHex)).decode("session-a", 0, stored))
    }

    @Test
    fun `the feature decrypts under the encryptionKeyFallbacks from the file`() {
        enable("encryptionKey = \"$keyHex\"\nencryptionKeyFallbacks = \"$fallbackHex\"")
        val stored = AesGcmSessionValueCodec(SessionEncryptionKey.parse(fallbackHex)).encode("session-a", 0, value)

        assertContentEquals(value, configuredSessionValueCodec().decode("session-a", 0, stored))
    }

    @Test
    fun `the feature on selects the AES-256-GCM codec`() {
        enable("""encryptionKey = "$keyHex"""")

        assertIs<AesGcmSessionValueCodec>(configuredSessionValueCodec())
    }

    /** The catalog is registered, so that the feature's default decides, as at a real start. */
    @Test
    fun `the feature off keeps the identity codec`() {
        runBlocking { FeatureManager.registerCatalog(OSSVerifier2FeatureCatalog) }

        assertSame(VerificationSessionValueCodec.Identity, configuredSessionValueCodec())
    }

    // --- What stops start ---

    @Test
    fun `a key of 63 characters stops start`() {
        assertTrue(enable("""encryptionKey = "${keyHex.drop(1)}"""").isFailure)
    }

    @Test
    fun `a key that is not hex stops start`() {
        assertTrue(enable("""encryptionKey = "${"zz" + keyHex.drop(2)}"""").isFailure)
    }

    @Test
    fun `an empty key stops start`() {
        assertTrue(enable("""encryptionKey = """"").isFailure)
    }

    @Test
    fun `a missing key stops start`() {
        assertTrue(enable("""encryptionKeyFallbacks = "$fallbackHex"""").isFailure)
    }

    @Test
    fun `a malformed fallback key stops start`() {
        assertTrue(enable("encryptionKey = \"$keyHex\"\nencryptionKeyFallbacks = \"$fallbackHex,${fallbackHex.drop(1)}\"").isFailure)
    }

    // --- What start logs. ConfigManager logs a failed load with the stack trace of this same exception, and
    // FeatureManager logs a failed onEnable with it. It logs a loaded config through toString. ---

    @Test
    fun `a malformed key is never named in the start failure`() {
        val almostKey = keyHex.drop(1)
        val failure = enable("""encryptionKey = "$almostKey"""").exceptionOrNull()!!

        assertFalse(almostKey in failure.stackTraceToString())
    }

    @Test
    fun `a key of the wrong HOCON type is never named in the start failure`() {
        val failure = enable("encryptionKey = \"$keyHex\"\nencryptionKeyFallbacks = [\"$fallbackHex\"]").exceptionOrNull()!!

        assertFalse(fallbackHex in failure.stackTraceToString())
    }

    @Test
    fun `the loaded config never prints a key`() {
        enable("encryptionKey = \"$keyHex\"\nencryptionKeyFallbacks = \"$fallbackHex\"")
        val printed = ConfigManager.getConfig<VerificationSessionEncryptionConfig>().toString()

        assertFalse(keyHex in printed || fallbackHex in printed, printed)
    }
}
