package id.walt.crypto.keys

import id.walt.crypto.keys.PublicKeyIds.publicJwkForPublish
import id.walt.crypto.keys.PublicKeyIds.publicKeyId
import id.walt.crypto.keys.azure.AzureKeyRestApi
import id.walt.crypto.keys.jwk.JWKKey
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class PublicKeyIdsTest {

    @Test
    fun azureHsmNormalizationRejectsUnsupportedTypesAndIncompletePublicKeys() = runTest {
        val publicKey = JWKKey.generate(KeyType.secp256r1).getPublicKey().exportJWKObject()
        for (invalid in listOf(
            JsonObject(publicKey + mapOf("kty" to JsonPrimitive("oct-HSM"), "kid" to JsonPrimitive("vault-id"))),
            JsonObject((publicKey - "x") + mapOf("kty" to JsonPrimitive("EC-HSM"), "kid" to JsonPrimitive("vault-id"))),
        )) assertFailsWith<IllegalArgumentException> { AzureKeyRestApi.AzureKeyFunctions.parseAzurePublicKey(invalid) }
    }

    @Test
    fun azureHsmPublicKeysHaveStandardTypesAndKeepTheSoftwareThumbprint() = runTest {
        for (type in listOf(KeyType.secp256r1, KeyType.secp256k1, KeyType.RSA)) {
            val material = JWKKey.generate(type).getPublicKey()
            val azureType = "${type.jwkKty}-HSM"
            val vaultId = "https://example.vault.azure.net/keys/hsm/version-1"
            val response = JsonObject(material.exportJWKObject() + mapOf(
                "kid" to JsonPrimitive(vaultId), "kty" to JsonPrimitive(azureType),
                "key_ops" to JsonArray(listOf(JsonPrimitive("sign"), JsonPrimitive("verify"))),
            ) + if (type == KeyType.secp256k1) mapOf("crv" to JsonPrimitive("P-256K")) else emptyMap())
            val parsed = AzureKeyRestApi.AzureKeyFunctions.parseAzurePublicKey(response)
            assertEquals(azureType, parsed.azureKeyType)
            assertEquals(type, parsed.keyType)
            assertEquals(vaultId, parsed.kid)
            assertEquals(material.getThumbprint(), parsed.publicKey.getThumbprint())
            assertEquals(type.jwkKty, parsed.publicKey.exportJWKObject().getValue("kty").jsonPrimitive.content)
            assertFalse(parsed.publicKey.exportJWKObject().containsKey("key_ops"))
        }
    }

    @Test
    fun publicKeyIdUsesThumbprintWhenJwkKidIsHttpUrl() = runTest {
        val material = JWKKey.generate(KeyType.secp256r1).getPublicKey()
        val thumbprint = material.getThumbprint()
        val withVaultKid = JWKKey.importJWK(
            JsonObject(
                material.exportJWKObject() + ("kid" to JsonPrimitive("https://example.vault.azure.net/keys/k/v1"))
            ).toString()
        ).getOrThrow()

        assertTrue(PublicKeyIds.isHttpKeyId(withVaultKid.getKeyId()))
        assertEquals(thumbprint, withVaultKid.publicKeyId())
        val published = withVaultKid.publicJwkForPublish()
        assertEquals(thumbprint, published["kid"]!!.jsonPrimitive.content)
        assertFalse(published["kid"]!!.jsonPrimitive.content.contains("vault.azure.net"))
    }

    @Test
    fun parseAzurePublicKeyStripsVaultKidAndExposesThumbprint() = runTest {
        val material = JWKKey.generate(KeyType.secp256r1).getPublicKey()
        val thumbprint = material.getThumbprint()
        val vaultUrl = "https://example.vault.azure.net/keys/demo/version-1"
        val azureStyleJwk = JsonObject(
            material.exportJWKObject().toMutableMap().apply {
                put("kid", JsonPrimitive(vaultUrl))
                put("key_ops", JsonPrimitive("sign"))
            }
        )

        val parsed = AzureKeyRestApi.AzureKeyFunctions.parseAzurePublicKey(azureStyleJwk)
        assertEquals(vaultUrl, parsed.kid)
        assertEquals(thumbprint, parsed.publicKey.getKeyId())
        assertEquals(thumbprint, parsed.publicKey.getThumbprint())
        assertFalse(parsed.publicKey.exportJWKObject()["kid"]!!.jsonPrimitive.content.contains("https://"))

        val azureKey = AzureKeyRestApi(
            id = vaultUrl,
            _keyType = KeyType.secp256r1,
            _publicKey = DirectSerializedKey(parsed.publicKey),
        )
        assertEquals(vaultUrl, azureKey.keyIdUrl)
        assertEquals(thumbprint, azureKey.getKeyId())
        assertEquals(thumbprint, azureKey.getThumbprint())
        assertEquals(thumbprint, azureKey.exportJWKObject()["kid"]!!.jsonPrimitive.content)
    }
}
