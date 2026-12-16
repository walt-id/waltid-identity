package id.walt.crypto.keys.azure

import com.azure.core.http.rest.PagedIterable
import com.azure.core.http.HttpResponse
import com.azure.core.exception.HttpResponseException
import com.azure.core.exception.ResourceNotFoundException
import com.azure.json.JsonProviders
import com.nimbusds.jose.jwk.JWK
import com.azure.security.keyvault.keys.KeyClient
import com.azure.security.keyvault.keys.cryptography.CryptographyAsyncClient
import com.azure.security.keyvault.keys.cryptography.models.SignResult
import com.azure.security.keyvault.keys.cryptography.models.SignatureAlgorithm
import com.azure.security.keyvault.keys.cryptography.models.VerifyResult
import com.azure.security.keyvault.keys.models.KeyCurveName
import com.azure.security.keyvault.keys.models.KeyProperties
import com.azure.security.keyvault.keys.models.KeyVaultKey
import id.walt.crypto.exceptions.KeyNotFoundException
import id.walt.crypto.exceptions.SigningException
import id.walt.crypto.exceptions.UnauthorizedKeyAccess
import id.walt.crypto.exceptions.KeyVaultUnavailable
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto2.algorithms.EcdsaSignatureCodec
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import reactor.core.publisher.Mono
import java.security.MessageDigest
import java.text.ParseException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertIs

class AzureSdkKeyVersionTest {
    private val keyClient = mockk<KeyClient>()
    private val cryptoClient = mockk<CryptographyAsyncClient>()

    @BeforeTest
    fun mockAzure() {
        mockkObject(KeyVaultClientFactory)
        every { KeyVaultClientFactory.keyClient(VAULT) } returns keyClient
        every { KeyVaultClientFactory.cryptoClient(VAULT, NAME, ORIGINAL_VERSION) } returns cryptoClient
    }

    @AfterTest
    fun restoreAzure() {
        unmockkObject(KeyVaultClientFactory)
    }

    @Test
    fun `restored SDK key retains its published P-256K key ID`() = runTest {
        WaltCryptoAzure.init()
        val record = requireNotNull(javaClass.getResource("/serialized/azure-sdk-secp256k1.json")).readText()
        val key = assertIs<AzureKey>(KeyManager.resolveSerializedKey(record))
        val savedKid = "4DlVckERsBSrzHOp1N97mEyWZHzbwbC8xtCfbf-ddZ4"

        assertEquals(savedKid, key.getKeyId())
        assertEquals(JsonPrimitive(savedKid), key.exportJWKObject()["kid"])
    }

    @Test
    fun `SDK generation requests the secp256k1 curve from Key Vault`() = runTest {
        val publicKey = JWKKey.generate(KeyType.secp256k1).getPublicKey()
        val response = remoteKey(ORIGINAL_VERSION, publicKey)
        every { keyClient.createEcKey(match { it.name == NAME && it.curveName == KeyCurveName.P_256K }) } returns response

        val key = AzureKey.generateKey(KeyType.secp256k1, AzureKeyMetadataSDK(AzureSDKAuth(VAULT), keyName = NAME))

        assertEquals(publicKey.getThumbprint(), key.getPublicKey().getThumbprint())
    }

    @Test
    fun `real Azure SDK HSM key JSON is rejected by an unnormalized RFC JWK parser`() = runTest {
        for (type in listOf(KeyType.secp256r1, KeyType.RSA)) {
            val publicKey = JWKKey.generate(type).getPublicKey()
            val hsmType = "${type.jwkKty}-HSM"
            val remote = remoteKey(ORIGINAL_VERSION, publicKey, hsmType)
            assertEquals(hsmType, remote.key.keyType.toString())
            val failure = assertFailsWith<ParseException> { JWK.parse(remote.key.toString()) }
            assertTrue(failure.message.orEmpty().contains("Unsupported key type"), failure.message)
        }
    }

    @Test
    fun `restored HSM keys resolve their version and sign with the original public key`() = runTest {
        WaltCryptoAzure.init()
        for (type in listOf(KeyType.secp256r1, KeyType.RSA)) for (id in listOf(NAME, "keys/$NAME")) {
            val original = JWKKey.generate(type)
            val publicKey = original.getPublicKey()
            val message = """{"sub":"azure-hsm-regression"}""".encodeToByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(message)
            val originalSignature = original.signRaw(message)
            val azureSignature = if (type == KeyType.RSA) originalSignature else EcdsaSignatureCodec.derToP1363(originalSignature, 32)
            val algorithm = if (type == KeyType.RSA) SignatureAlgorithm.RS256 else SignatureAlgorithm.ES256
            every { keyClient.getKey(NAME) } returns remoteKey(ORIGINAL_VERSION, publicKey, "${type.jwkKty}-HSM")
            every { cryptoClient.sign(algorithm, digest) } returns Mono.just(mockk<SignResult> {
                every { signature } returns azureSignature
            })

            // Serialize and restore the configured key, as an issuer restart does.
            val encoded = KeySerialization.serializeKey(stored(publicKey, id))
            val restored = assertIs<AzureKey>(KeyManager.resolveSerializedKey(encoded))
            assertEquals(id, restored.id)
            assertTrue(publicKey.verifyRaw(restored.signRaw(message), message).isSuccess)
            assertEquals(publicKey.getThumbprint(), restored.getPublicKey().getThumbprint())
            val localJws = original.signJws(message).split('.')
            val jwsDigest = MessageDigest.getInstance("SHA-256").digest("${localJws[0]}.${localJws[1]}".encodeToByteArray())
            every { cryptoClient.sign(algorithm, jwsDigest) } returns Mono.just(mockk<SignResult> {
                every { signature } returns localJws[2].decodeFromBase64Url()
            })
            assertTrue(publicKey.verifyJws(restored.signJws(message)).isSuccess)
        }
    }

    @Test
    fun `restored signing key follows its original public key after rotation`() = runTest {
        assertOriginalVersionAfterRotation("EC")
    }

    @Test
    fun `restored HSM signing key follows its original public key after rotation`() = runTest {
        assertOriginalVersionAfterRotation("EC-HSM")
    }

    private suspend fun assertOriginalVersionAfterRotation(azureType: String) {
        val original = JWKKey.generate(KeyType.secp256r1)
        val rotated = JWKKey.generate(KeyType.secp256r1)
        val publicKey = original.getPublicKey()
        val message = "after Azure rotation".encodeToByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(message)
        val rawSignature = EcdsaSignatureCodec.derToP1363(original.signRaw(message), 32)
        every { keyClient.getKey(NAME) } returns remoteKey("version-2", rotated.getPublicKey(), azureType)
        every { keyClient.listPropertiesOfKeyVersions(NAME) } returns keyVersions("version-2", ORIGINAL_VERSION)
        every { keyClient.getKey(NAME, ORIGINAL_VERSION) } returns remoteKey(ORIGINAL_VERSION, publicKey, azureType)
        every { cryptoClient.sign(SignatureAlgorithm.ES256, digest) } returns Mono.just(mockk<SignResult> {
            every { signature } returns rawSignature
        })

        val key = stored(publicKey)
        val signature = key.signRaw(message)
        assertEquals(publicKey.getThumbprint(), key.getPublicKey().getThumbprint())
        assertTrue(publicKey.verifyRaw(signature, message).isSuccess)
        assertTrue(rotated.getPublicKey().verifyRaw(signature, message).isFailure)
        verify(exactly = 1) { KeyVaultClientFactory.cryptoClient(VAULT, NAME, ORIGINAL_VERSION) }
    }

    @Test
    fun `SDK public key fetch handles software and HSM keys`() = runTest {
        for (type in listOf(KeyType.secp256r1, KeyType.secp256k1, KeyType.RSA)) for (hsm in listOf(false, true)) {
            val publicKey = JWKKey.generate(type).getPublicKey()
            every { keyClient.getKey(NAME) } returns remoteKey(ORIGINAL_VERSION, publicKey,
                type.jwkKty + if (hsm) "-HSM" else "")
            val loaded = AzureKey(AzureKeyMetadataSDK(AzureSDKAuth(VAULT)), "keys/$NAME", _keyType = type).getPublicKey()
            assertEquals(type, loaded.keyType)
            assertEquals(publicKey.getThumbprint(), loaded.getThumbprint())
        }
    }

    @Test
    fun `signing failure preserves the SDK exception message and cause`() = runTest {
        val publicKey = JWKKey.generate(KeyType.secp256r1).getPublicKey()
        val cause = IllegalStateException("Azure diagnostic")
        every { keyClient.getKey(NAME) } throws cause
        val failure = assertFailsWith<SigningException> { stored(publicKey).signRaw(byteArrayOf(1)) }
        assertTrue(failure.message.orEmpty().contains("Azure diagnostic"))
        assertTrue(failure.cause is IllegalStateException)
        assertEquals(cause.message, failure.cause?.message)
    }

    @Test
    fun `missing keys and vault access failures keep their domain exceptions`() = runTest {
        val publicKey = JWKKey.generate(KeyType.secp256r1).getPublicKey()
        for (status in listOf(404, 403, 503)) {
            val response = mockk<HttpResponse> { every { statusCode } returns status }
            val cause = if (status == 404) ResourceNotFoundException("not found", response)
            else HttpResponseException("vault error", response)
            every { keyClient.getKey(NAME) } throws cause
            val failure = assertFailsWith<Exception> { stored(publicKey).signRaw(byteArrayOf(1)) }
            when (status) {
                404 -> assertIs<KeyNotFoundException>(failure)
                403 -> assertIs<UnauthorizedKeyAccess>(failure)
                else -> assertIs<KeyVaultUnavailable>(failure)
            }
            assertEquals(cause.message, failure.cause?.message)
        }
    }

    @Test
    fun `fails before signing when no version matches the stored public key`() = runTest {
        val original = JWKKey.generate(KeyType.secp256r1).getPublicKey()
        val rotated = JWKKey.generate(KeyType.secp256r1).getPublicKey()
        every { keyClient.getKey(NAME) } returns remoteKey("version-2", rotated)
        every { keyClient.listPropertiesOfKeyVersions(NAME) } returns keyVersions("version-2")

        val failure = assertFailsWith<KeyNotFoundException> { stored(original).signRaw(byteArrayOf(1)) }
        assertTrue(failure.message.orEmpty().contains("matches the stored public key"))
        verify(exactly = 0) { KeyVaultClientFactory.cryptoClient(any(), any(), any()) }
    }

    @Test
    fun `verify converts a valid 64 byte DER signature before sending it to Azure`() = runTest {
        val publicKey = JWKKey.importJWK(
            """{"kty":"EC","crv":"P-256","x":"ptjZBacR13ovjMYQZwwD-P5MsUBt9M1Rq17gx7S5Ytc","y":"HESgKQDNUBpxBB-0-Md4A2e1RrZh0Hvpx39q0dgm-8k"}""",
        ).getOrThrow()
        val message = "azure DER fixture".encodeToByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(message)
        val der = ("303e02206b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "021a0102030405060708090a0b0c0d0e0f101112131415161718191a").hexToByteArray()
        val raw = ("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "0000000000000102030405060708090a0b0c0d0e0f101112131415161718191a").hexToByteArray()
        assertEquals(64, der.size)
        assertTrue(publicKey.verifyRaw(der, message).isSuccess)
        every { keyClient.getKey(NAME) } returns remoteKey(ORIGINAL_VERSION, publicKey)
        val sent = mutableListOf<ByteArray>()
        every { cryptoClient.verify(SignatureAlgorithm.ES256, digest, capture(sent)) } returns
            Mono.just(mockk<VerifyResult> { every { isValid } returns true })

        val key = stored(publicKey)
        assertContentEquals(message, key.verifyRaw(der, message).getOrThrow())
        assertContentEquals(message, key.verifyRaw(raw, message).getOrThrow())
        assertEquals(2, sent.size)
        sent.forEach { assertContentEquals(raw, it) }
    }

    private fun stored(publicKey: Key, id: String = NAME) = AzureKey(
        AzureKeyMetadataSDK(AzureSDKAuth(VAULT)),
        id,
        DirectSerializedKey(publicKey),
        publicKey.keyType,
    )

    private suspend fun remoteKey(version: String, publicKey: Key, azureType: String = publicKey.keyType.jwkKty): KeyVaultKey {
        val jwk = JsonObject(publicKey.exportJWKObject() + mapOf(
            "kid" to JsonPrimitive("$VAULT/keys/$NAME/$version"),
            "kty" to JsonPrimitive(azureType),
            "key_ops" to JsonArray(listOf(JsonPrimitive("sign"), JsonPrimitive("verify"))),
        ) + if (publicKey.keyType == KeyType.secp256k1) mapOf("crv" to JsonPrimitive("P-256K")) else emptyMap())
        return JsonProviders.createReader("""{"key":$jwk,"attributes":{"enabled":true}}""")
            .use { KeyVaultKey.fromJson(it) }
    }

    private fun keyVersions(vararg versions: String): PagedIterable<KeyProperties> = mockk {
        every { iterator() } answers { versions.map(::keyProperties).toMutableList().iterator() }
    }

    private fun keyProperties(keyVersion: String): KeyProperties = mockk {
        every { version } returns keyVersion
    }

    private companion object {
        const val VAULT = "https://vault.example"
        const val NAME = "test-key"
        const val ORIGINAL_VERSION = "version-1"
    }
}
