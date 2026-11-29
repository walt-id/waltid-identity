import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.tse.latestVaultPublicKey
import id.walt.crypto.keys.tse.stripVaultSignaturePrefix
import id.walt.crypto.keys.tse.TSEAuth
import id.walt.crypto.keys.tse.TSEKey
import id.walt.crypto.keys.tse.vaultPublicKey
import id.walt.crypto.keys.tse.vaultSignBody
import id.walt.crypto.keys.tse.vaultSignParameters
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VaultSignaturePrefixTest {

    @Test
    fun stripsV1Prefix() {
        assertEquals("abc==", stripVaultSignaturePrefix("vault:v1:abc=="))
    }

    @Test
    fun stripsV2Prefix() {
        assertEquals("abc==", stripVaultSignaturePrefix("vault:v2:abc=="))
    }

    @Test
    fun stripsHighVersionPrefix() {
        assertEquals("abc==", stripVaultSignaturePrefix("vault:v99:abc=="))
    }

    @Test
    fun leavesUnprefixedSignatureUnchanged() {
        assertEquals("abc==", stripVaultSignaturePrefix("abc=="))
    }
}

class VaultLatestPublicKeyTest {

    // Shape from Vault API docs, GET /transit/keys/:name ("keys" map keyed by version, "latest_version").
    private val rotatedKey = Json.parseToJsonElement(
        """{"latest_version":2,"keys":{"1":{"public_key":"PEM-V1"},"2":{"public_key":"PEM-V2"}}}"""
    ).jsonObject

    @Test
    fun picksLatestVersionAfterRotation() {
        assertEquals("PEM-V2", latestVaultPublicKey(rotatedKey))
    }

    @Test
    fun defaultsToVersionOneWhenLatestVersionAbsent() {
        val unrotated = Json.parseToJsonElement("""{"keys":{"1":{"public_key":"PEM-V1"}}}""").jsonObject
        assertEquals("PEM-V1", latestVaultPublicKey(unrotated))
    }

    @Test
    fun returnsNullWhenKeysMissing() {
        assertEquals(null, latestVaultPublicKey(Json.parseToJsonElement("""{"latest_version":1}""").jsonObject))
    }
}

// Expected values are Vault Transit sign-endpoint parameter names/values
// (https://developer.hashicorp.com/vault/api-docs/secret/transit#sign-data), chosen to match
// the JWS alg each KeyType advertises (ES256/ES384/ES512, RS256/RS384/RS512, EdDSA).
class VaultSignParametersTest {

    @Test
    fun ed25519SendsNoHashOrSignatureAlgorithm() {
        assertEquals(emptyMap(), vaultSignParameters(KeyType.Ed25519))
    }

    @Test
    fun ecKeysSendMatchingHashOnly() {
        assertEquals(mapOf("hash_algorithm" to "sha2-256"), vaultSignParameters(KeyType.secp256r1))
        assertEquals(mapOf("hash_algorithm" to "sha2-384"), vaultSignParameters(KeyType.secp384r1))
        assertEquals(mapOf("hash_algorithm" to "sha2-512"), vaultSignParameters(KeyType.secp521r1))
    }

    @Test
    fun rsaKeysSendPkcs1v15AndMatchingHash() {
        assertEquals(mapOf("hash_algorithm" to "sha2-256", "signature_algorithm" to "pkcs1v15"), vaultSignParameters(KeyType.RSA))
        assertEquals(mapOf("hash_algorithm" to "sha2-384", "signature_algorithm" to "pkcs1v15"), vaultSignParameters(KeyType.RSA3072))
        assertEquals(mapOf("hash_algorithm" to "sha2-512", "signature_algorithm" to "pkcs1v15"), vaultSignParameters(KeyType.RSA4096))
    }
}

// A pinned TSEKey signs and publishes one Vault key version, so the DID an issuer advertises
// cannot drift from the key that signs when the Transit key rotates.
class VaultKeyVersionPinTest {

    private val rotatedKey = Json.parseToJsonElement(
        """{"latest_version":2,"keys":{"1":{"public_key":"PEM-V1"},"2":{"public_key":"PEM-V2"}}}"""
    ).jsonObject

    @Test
    fun pinnedVersionPicksThatVersionAfterRotation() {
        assertEquals("PEM-V1", vaultPublicKey(rotatedKey, keyVersion = 1))
    }

    @Test
    fun unpinnedVersionPicksLatest() {
        assertEquals("PEM-V2", vaultPublicKey(rotatedKey, keyVersion = null))
    }

    @Test
    fun pinnedVersionAbsentFromVaultReturnsNull() {
        assertEquals(null, vaultPublicKey(rotatedKey, keyVersion = 3))
    }

    @Test
    fun pinnedSignBodySendsKeyVersion() {
        assertEquals(JsonPrimitive(1), vaultSignBody(byteArrayOf(1), KeyType.Ed25519, keyVersion = 1)["key_version"])
    }

    @Test
    fun unpinnedSignBodyOmitsKeyVersion() {
        assertEquals(null, vaultSignBody(byteArrayOf(1), KeyType.Ed25519, keyVersion = null)["key_version"])
    }

    @Test
    fun signBodyKeepsInputAndKeyTypeParameters() {
        val body = vaultSignBody(byteArrayOf(1), KeyType.RSA, keyVersion = 2)
        assertEquals(
            mapOf(
                "input" to JsonPrimitive("AQ=="),
                "hash_algorithm" to JsonPrimitive("sha2-256"),
                "signature_algorithm" to JsonPrimitive("pkcs1v15"),
                "key_version" to JsonPrimitive(2),
            ),
            body.toMap()
        )
    }

    @Test
    fun keyWithoutKeyVersionDeserializesUnpinned() {
        val key = Json.decodeFromString(TSEKey.serializer(), """{"server":"http://vault","id":"k","auth":{"accessKey":"t"}}""")
        assertEquals(null, key.keyVersion)
    }

    @Test
    fun keyWithKeyVersionDeserializesPinned() {
        val key = Json.decodeFromString(TSEKey.serializer(), """{"server":"http://vault","id":"k","auth":{"accessKey":"t"},"keyVersion":2}""")
        assertEquals(2, key.keyVersion)
    }

    @Test
    fun zeroKeyVersionIsRejected() {
        // Vault reads key_version 0 as "latest", which would silently undo the pin.
        assertFailsWith<IllegalArgumentException> { TSEKey(server = "http://vault", auth = TSEAuth(accessKey = "t"), id = "k", keyVersion = 0) }
    }

    @Test
    fun zeroKeyVersionIsRejectedOnDeserialization() {
        assertFailsWith<IllegalArgumentException> {
            Json.decodeFromString(TSEKey.serializer(), """{"server":"http://vault","id":"k","auth":{"accessKey":"t"},"keyVersion":0}""")
        }
    }

    @Test
    fun negativeKeyVersionIsRejectedOnDeserialization() {
        assertFailsWith<IllegalArgumentException> {
            Json.decodeFromString(TSEKey.serializer(), """{"server":"http://vault","id":"k","auth":{"accessKey":"t"},"keyVersion":-1}""")
        }
    }

    @Test
    fun pinnedKeyDropsCachedPublicKeyFromAnotherVersion() {
        val key = Json.decodeFromString(
            TSEKey.serializer(),
            """{"server":"http://vault","id":"k","auth":{"accessKey":"t"},"keyVersion":1,"_keyType":"Ed25519","_publicKey":[1,2,3]}"""
        )
        assertEquals(false, "_publicKey" in Json.encodeToString(TSEKey.serializer(), key))
    }

    @Test
    fun unpinnedKeySerializesWithoutKeyVersion() {
        val key = TSEKey(server = "http://vault", auth = TSEAuth(accessKey = "t"), id = "k")
        assertEquals(false, "keyVersion" in Json.encodeToString(TSEKey.serializer(), key))
    }
}
