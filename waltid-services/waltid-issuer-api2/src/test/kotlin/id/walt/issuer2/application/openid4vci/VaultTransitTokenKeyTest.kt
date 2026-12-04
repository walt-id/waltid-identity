package id.walt.issuer2.application.openid4vci

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The parts of [VaultTransitTokenKey] that need no Vault. Issuer2VaultTokenKeyTest has the rest. */
class VaultTransitTokenKeyTest {

    @Test
    fun `a tse server splits into crypto2's API base and mount`() {
        assertEquals("http://127.0.0.1:8200/v1" to "transit", VaultTransitTokenKey.splitServer("http://127.0.0.1:8200/v1/transit"))
        assertEquals("https://vault.example/v1" to "kms", VaultTransitTokenKey.splitServer("https://vault.example/v1/kms/"))
    }

    @Test
    fun `a tse server that is not address, v1, mount is refused`() {
        for (server in listOf("http://127.0.0.1:8200", "http://127.0.0.1:8200/v1", "http://127.0.0.1:8200/transit", "transit")) {
            assertFailsWith<IllegalArgumentException>(server) { VaultTransitTokenKey.splitServer(server) }
        }
    }

    @Test
    fun `the token key takes the tse key's Vault token and refuses AppRole and userpass`() {
        assertEquals("t", VaultTransitTokenKey.credential(tse { putJsonObject("auth") { put("accessKey", "t") } }).value)
        assertEquals("legacy", VaultTransitTokenKey.credential(tse { put("accessKey", "legacy") }).value)
        val refused = listOf(
            tse { putJsonObject("auth") { put("roleId", "r"); put("secretId", "s") } },
            tse { putJsonObject("auth") { put("username", "u"); put("password", "p"); put("userpassPath", "people") } },
            tse { putJsonObject("auth") {} },
        )
        for (key in refused) {
            assertFailsWith<IllegalArgumentException>(key.toString()) { VaultTransitTokenKey.credential(key) }
        }
    }

    @Test
    fun `only a pinned tse key qualifies`() {
        assertTrue(VaultTransitTokenKey.applies(tse { put("keyVersion", 1) }))
        assertFalse(VaultTransitTokenKey.applies(tse {}))
        assertFalse(VaultTransitTokenKey.applies(tse { put("keyVersion", JsonNull) }), "an explicit null is unpinned")
        assertFalse(VaultTransitTokenKey.applies(buildJsonObject { put("type", "jwk"); put("keyVersion", 1) }))
    }

    private fun tse(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("type", "tse")
        put("server", "http://127.0.0.1:8200/v1/transit")
        put("id", "oid4vc1-ci-token")
        block()
    }
}
