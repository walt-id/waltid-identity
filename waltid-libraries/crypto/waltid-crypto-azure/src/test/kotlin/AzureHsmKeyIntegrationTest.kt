package id.walt.crypto.keys.azure

import com.azure.security.keyvault.keys.models.CreateEcKeyOptions
import com.azure.security.keyvault.keys.models.CreateRsaKeyOptions
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.KeySerialization
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** Opt-in test against an existing Premium vault; uses the normal DefaultAzureCredential chain. */
@EnabledIfEnvironmentVariable(named = "AZURE_HSM_KEY_VAULT_URL", matches = "https://.+")
class AzureHsmKeyIntegrationTest {
    @Test
    fun hsmEcAndRsaKeysSignAfterConfigurationReload() = runTest(timeout = 3.minutes) {
        WaltCryptoAzure.init()
        val vault = System.getenv("AZURE_HSM_KEY_VAULT_URL")
        val client = KeyVaultClientFactory.keyClient(vault)
        for (type in listOf(KeyType.secp256r1, KeyType.RSA)) {
            val name = "wal1895-${UUID.randomUUID()}"
            val created = withContext(Dispatchers.IO) {
                when (type) {
                    KeyType.RSA -> client.createRsaKey(CreateRsaKeyOptions(name).setHardwareProtected(true))
                    else -> client.createEcKey(CreateEcKeyOptions(name).setHardwareProtected(true))
                }
            }
            try {
                assertEquals("${type.jwkKty}-HSM", created.keyType.toString())
                val key = AzureKey(AzureKeyMetadataSDK(AzureSDKAuth(vault)), name, _keyType = type)
                val publicKey = key.getPublicKey()
                val encoded = KeySerialization.serializeKey(key)
                val restored = assertIs<AzureKey>(KeyManager.resolveSerializedKey(encoded))
                val message = """{"sub":"azure-hsm-regression"}""".encodeToByteArray()
                assertTrue(publicKey.verifyRaw(restored.signRaw(message), message).isSuccess)
                assertTrue(publicKey.verifyJws(restored.signJws(message)).isSuccess)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { client.beginDeleteKey(name).waitForCompletion() }
            }
        }
    }
}
