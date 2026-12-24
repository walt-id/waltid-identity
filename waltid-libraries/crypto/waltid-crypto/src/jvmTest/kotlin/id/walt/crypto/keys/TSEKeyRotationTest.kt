package id.walt.crypto.keys

import id.walt.crypto.exceptions.KeyNotFoundException
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.keys.tse.TSEAuth
import id.walt.crypto.keys.tse.TSEKey
import id.walt.crypto.keys.tse.TSEKeyMetadata
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Sign/verify across a Vault Transit key rotation, for every key type the adapter maps, including a key
 * serialized before the rotation and restored afterwards.
 *
 * Runs against a real Vault (VAULT_ADDR / VAULT_TOKEN, defaulting to the README dev server) and is
 * skipped unless that Vault accepts the token.
 */
@EnabledIf("isVaultAvailable")
class TSEKeyRotationTest {

    private val server = "$vaultAddr/v1/transit"
    private val auth = TSEAuth(accessKey = vaultToken)

    @ParameterizedTest
    @EnumSource(KeyType::class, names = ["Ed25519", "secp256r1", "secp384r1", "secp521r1", "RSA", "RSA3072", "RSA4096"])
    fun signsAndVerifiesAfterKeyRotation(keyType: KeyType) = runTest(timeout = 2.minutes) {
        val key = TSEKey.generate(keyType, TSEKeyMetadata(server, auth))
        try {
            val plaintext = "rotation test".encodeToByteArray()
            val publicKeyV1 = key.getPublicKeyRepresentation()
            assertTrue(key.verifyRaw(key.signRaw(plaintext), plaintext).isSuccess, "v1 sign/verify")

            // Persist as an issuer would, then rotate in Vault while the serialized form still holds the v1 public key.
            val serialized = KeySerialization.serializeKey(key)
            val rotate = HttpClient().use { it.post("$server/keys/${key.id}/rotate") { header("X-Vault-Token", vaultToken) } }
            assertTrue(rotate.status.isSuccess(), "rotate returned ${rotate.status}")

            // Restart path: the restored key must publish the rotated key, not the one it was serialized with.
            val rotated = KeyManager.resolveSerializedKey(serialized)
            assertFalse(publicKeyV1.contentEquals(rotated.getPublicKeyRepresentation()), "public key must move to v2")

            val signatureV2 = rotated.signRaw(plaintext) as ByteArray
            assertTrue(rotated.verifyRaw(signatureV2, plaintext).isSuccess, "v2 signature must verify against published key")

            val jws = rotated.signJws("""{"sub":"rotation"}""".encodeToByteArray(), emptyMap())
            assertTrue(rotated.verifyJws(jws).isSuccess, "JWS round trip after rotation")
        } finally {
            key.delete()
        }
    }

    @ParameterizedTest
    @EnumSource(KeyType::class, names = ["Ed25519", "secp256r1", "secp384r1", "secp521r1", "RSA", "RSA3072", "RSA4096"])
    fun jwsVerifiesUnderThePublishedPublicKey(keyType: KeyType) = runTest(timeout = 2.minutes) {
        val key = TSEKey.generate(keyType, TSEKeyMetadata(server, auth))
        try {
            val jws = key.signJws("""{"sub":"jws"}""".encodeToByteArray(), emptyMap())
            val publicKey = JWKKey.importRawPublicKey(keyType, key.getPublicKeyRepresentation(), null)
            assertTrue(publicKey.verifyJws(jws).isSuccess, "a JWS verifier must accept the signature")
            assertTrue(key.verifyJws(jws).isSuccess, "JWS round trip")
        } finally {
            key.delete()
        }
    }

    // An issuer pinned to v1 must keep signing with v1 after a rotation, so its v1 DID stays true.
    @ParameterizedTest
    @EnumSource(KeyType::class, names = ["Ed25519", "secp256r1", "RSA"])
    fun pinnedKeySignsWithItsVersionAfterKeyRotation(keyType: KeyType) = runTest(timeout = 2.minutes) {
        val key = TSEKey.generate(keyType, TSEKeyMetadata(server, auth))
        try {
            val publicKeyV1 = key.getPublicKeyRepresentation()
            val rotate = HttpClient().use { it.post("$server/keys/${key.id}/rotate") { header("X-Vault-Token", vaultToken) } }
            assertTrue(rotate.status.isSuccess(), "rotate returned ${rotate.status}")

            val pinned = KeyManager.resolveSerializedKey(pinnedTo(key, 1))
            assertTrue(publicKeyV1.contentEquals(pinned.getPublicKeyRepresentation()), "pinned key must publish v1")

            val plaintext = "pinned".encodeToByteArray()
            val v1Key = JWKKey.importRawPublicKey(keyType, publicKeyV1, null)
            assertTrue(v1Key.verifyRaw(pinned.signRaw(plaintext) as ByteArray, plaintext).isSuccess, "pinned signature must verify under v1")
        } finally {
            key.delete()
        }
    }

    @Test
    fun pinnedVersionMissingFromVaultFailsOnResolve() = runTest(timeout = 2.minutes) {
        val key = TSEKey.generate(KeyType.Ed25519, TSEKeyMetadata(server, auth))
        try {
            val error = assertFailsWith<KeyNotFoundException> { KeyManager.resolveSerializedKey(pinnedTo(key, 2)) }
            assertTrue(error.message!!.contains("version 2"), "error must name the missing version: ${error.message}")
        } finally {
            key.delete()
        }
    }

    private fun pinnedTo(key: TSEKey, version: Int): String = buildJsonObject {
        KeySerialization.serializeKeyToJson(key).jsonObject.forEach { (name, value) -> put(name, value) }
        put("keyVersion", version)
    }.toString()

    companion object {
        private val vaultAddr = System.getenv("VAULT_ADDR") ?: "http://127.0.0.1:8200"
        private val vaultToken = System.getenv("VAULT_TOKEN") ?: "dev-only-token"

        @JvmStatic
        fun isVaultAvailable() = runCatching {
            runBlocking {
                HttpClient().use { it.get("$vaultAddr/v1/auth/token/lookup-self") { header("X-Vault-Token", vaultToken) }.status }
            } == HttpStatusCode.OK
        }.getOrDefault(false)
    }
}
