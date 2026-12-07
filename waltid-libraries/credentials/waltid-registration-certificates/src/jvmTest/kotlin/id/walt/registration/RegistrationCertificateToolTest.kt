package id.walt.registration

import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyEncodingFormat
import id.walt.crypto.keys.DirectSerializedKey
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RegistrationCertificateToolTest {
    @Test
    fun `file tooling generates and validates certificates`() = runTest {
        val fixture = registrationFixture()
        val dir = Files.createTempDirectory("registration-tool-")
        try {
            fun path(name: String) = dir.resolve(name).toString()
            Files.writeString(dir.resolve("claims.json"), fixture.claims.toString())
            val jwk = requireNotNull(fixture.key.capabilities.privateKeyExporter).exportPrivateKey(KeyEncodingFormat.JWK) as EncodedKey.Jwk
            val legacyKey = JWKKey.importJWK(jwk.data.toByteArray().decodeToString()).getOrThrow()
            Files.writeString(dir.resolve("key.json"), Json.encodeToString(DirectSerializedKey(legacyKey)))
            Files.writeString(dir.resolve("chain.pem"), fixture.leaf.encodedPem)
            Files.writeString(dir.resolve("roots.pem"), fixture.root.encodedPem)
            runRegistrationTool(listOf("generate", path("claims.json"), path("key.json"), path("chain.pem"), path("output.jwt")))
            runRegistrationTool(listOf("validate", path("output.jwt"), path("roots.pem"), "registered-party"))
            assertEquals(fixture.claims, RegistrationCertificate.parse(Files.readString(dir.resolve("output.jwt"))).claims)
            assertFailsWith<IllegalArgumentException> {
                runRegistrationTool(listOf("validate", path("output.jwt"), path("roots.pem"), "other-party"))
            }
            Files.writeString(dir.resolve("claims.json"), "[]")
            assertFailsWith<IllegalArgumentException> {
                runRegistrationTool(listOf("generate", path("claims.json"), path("key.json"), path("chain.pem"), path("invalid.jwt")))
            }
            assertFalse(Files.exists(dir.resolve("invalid.jwt")))
            assertFailsWith<IllegalArgumentException> { runRegistrationTool(listOf("generate")) }
        } finally {
            Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
