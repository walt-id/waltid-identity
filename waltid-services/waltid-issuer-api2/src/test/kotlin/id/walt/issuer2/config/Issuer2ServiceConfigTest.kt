package id.walt.issuer2.config

import id.walt.openid4vci.metadata.issuer.signing.MetadataSigningMethod

import id.walt.commons.config.ConfigManager
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.migration.v1.V1KeyMigration
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.issuer2.application.openid4vci.OpenId4VciModule
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerificationMethod
import id.walt.trust.model.TrustedEntityType
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class Issuer2ServiceConfigTest {

    private val tempFiles = mutableListOf<Path>()

    @BeforeEach
    fun resetConfig() {
        clearIssuer2TestEnvironment()
    }

    @AfterEach
    fun clearConfig() {
        clearIssuer2TestEnvironment()
        tempFiles.forEach { Files.deleteIfExists(it) }
        tempFiles.clear()
    }

    @Test
    fun `service config does not enable client authentication by default`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
            """.trimIndent(),
        )

        assertNull(config.clientAuthenticationConfig)
        assertFalse(config.requirePkce)
        assertFalse(config.requireDpop)
        assertTrue(config.registeredParErrorCallbacks.isEmpty())
        assertEquals(300L, config.authorizationCodeLifetimeSeconds)
        assertNull(config.signedMetadata)
        assertNull(config.clientAttestationConfig())
        assertEquals(false, config.supportsPreAuthAnonymous())
        assertEquals("http://localhost:7002/openid4vci", config.openId4VciBaseUrl())
    }

    @Test
    fun `service config opts into issuer-managed PAR error callbacks`() {
        val config = loadServiceConfig(
            """
                baseUrl = "https://issuer.example"
                enforcePushedAuthorizationRequests = true
                registeredParErrorCallbacks {
                    "wallet.example" = "https://wallet.example/callback"
                    "another-wallet" = "https://another-wallet.example:8443/return"
                }
            """.trimIndent(),
        )

        assertEquals(
            mapOf("wallet.example" to "https://wallet.example/callback", "another-wallet" to "https://another-wallet.example:8443/return"),
            config.registeredParErrorCallbacks,
        )
    }

    @Test
    fun `service config rejects invalid PAR callback registrations`() {
        val config = Issuer2ServiceConfig(baseUrl = "https://issuer.example")
        val registrations = mapOf("wallet" to "https://wallet.example/callback")
        assertFails { config.copy(registeredParErrorCallbacks = registrations) }
        val requiredPar = config.copy(enforcePushedAuthorizationRequests = true)
        assertFails { requiredPar.copy(registeredParErrorCallbacks = mapOf(" " to registrations.getValue("wallet"))) }
        for (invalid in listOf(
            "/callback",
            "http://wallet.example/callback",
            "https:/callback",
            "https://user@wallet.example/callback",
            "https://wallet.example/callback?state=already-set",
            "https://wallet.example/callback#fragment",
            "https://[fe80::1%25eth0]/callback",
            "https://wallet.example:65536/callback",
        )) {
            assertFails("Expected rejection of $invalid") {
                requiredPar.copy(registeredParErrorCallbacks = mapOf("wallet" to invalid))
            }
        }
    }

    @Test
    fun `service config enforces the authorization code lifetime range`() {
        fun load(seconds: Long) = loadServiceConfig("baseUrl = \"http://localhost\"\nauthorizationCodeLifetimeSeconds = $seconds")

        for (seconds in listOf(1L, 15L, 60L, 300L, 600L)) {
            clearIssuer2TestEnvironment()
            assertEquals(seconds, load(seconds).authorizationCodeLifetimeSeconds)
        }
        for (seconds in listOf(0L, 601L)) {
            clearIssuer2TestEnvironment()
            assertFails { load(seconds) }
        }
    }

    @Test
    fun `service config decodes explicit PKCE enforcement`() {
        for (required in listOf(false, true)) {
            clearIssuer2TestEnvironment()
            val config = loadServiceConfig("baseUrl = \"http://localhost\"\nrequirePkce = $required")
            assertEquals(required, config.requirePkce)
        }
    }

    @Test
    fun `service config decodes explicit DPoP enforcement`() {
        for (required in listOf(false, true)) {
            clearIssuer2TestEnvironment()
            val config = loadServiceConfig("""
                baseUrl = "http://localhost"
                requireDpop = $required
            """.trimIndent())
            assertEquals(required, config.requireDpop)
        }
    }

    @Test
    fun `service config decodes the three inline or reference signing strategies`() {
        val jwk = JsonObject(mapOf("kty" to JsonPrimitive("EC"), "d" to JsonPrimitive("synthetic")))
        val cases = listOf(
            """{ type = "static-jwk", jwk = $jwk }""" to MetadataSigningMethod.StaticJwk(jwk),
            """{ type = "x509-chain", privateKeyPem = "synthetic", certificateChainPem = ["leaf", "intermediate"] }""" to
                MetadataSigningMethod.X509Chain("synthetic", listOf("leaf", "intermediate")),
            """{ type = "key-reference", reference = "metadata-key" }""" to MetadataSigningMethod.KeyReference("metadata-key"),
            """{ type = "key-reference", reference = "metadata-key", x5cReferences = ["leaf", "intermediate"] }""" to
                MetadataSigningMethod.KeyReference("metadata-key", listOf("leaf", "intermediate")),
        )
        for ((method, expected) in cases) {
            clearIssuer2TestEnvironment()
            val config = loadServiceConfig("baseUrl = \"http://localhost\"\nsignedMetadata { signingMethod = $method }")
            assertEquals(expected, config.signedMetadata?.signingMethod)
        }
    }

    @Test
    fun `inline signed metadata decodes multiline PEM and redacts private material`() {
        val jwk = JsonObject(mapOf("kty" to JsonPrimitive("EC"), "d" to JsonPrimitive("secret-inline-key")))
        val config = loadServiceConfig("""
            baseUrl = "http://localhost"
            signedMetadata { signingMethod { type = "static-jwk", jwk = $jwk } }
        """.trimIndent())
        assertEquals(MetadataSigningMethod.StaticJwk(jwk), config.signedMetadata?.signingMethod)
        assertFalse(config.toString().contains("secret-inline-key"))

        clearIssuer2TestEnvironment()
        val pem = "-----BEGIN PRIVATE KEY-----\nsecret-inline-pem\n-----END PRIVATE KEY-----"
        val leaf = "-----BEGIN CERTIFICATE-----\nsynthetic-leaf\n-----END CERTIFICATE-----"
        val intermediate = "-----BEGIN CERTIFICATE-----\nsynthetic-intermediate\n-----END CERTIFICATE-----"
        val certificateConfig = loadServiceConfig("""
            baseUrl = "http://localhost"
            signedMetadata {
                signingMethod {
                    type = "x509-chain"
                    privateKeyPem = ${hoconTripleQuoted(pem)}
                    certificateChainPem = [${hoconTripleQuoted(leaf)}, ${hoconTripleQuoted(intermediate)}]
                }
            }
        """.trimIndent())
        assertEquals(MetadataSigningMethod.X509Chain(pem, listOf(leaf, intermediate)), certificateConfig.signedMetadata?.signingMethod)
        assertFalse(certificateConfig.toString().contains("secret-inline-pem"))
    }

    @Test
    fun `unsupported file fields and invalid strategies fail without exposing values`() {
        val methods = listOf(
            "{}",
            """{ type = "unknown" }""",
            """{ type = "token-key" }""",
            """{ type = "jwk", jwk = { d = "secret-inline-key" } }""",
            """{ type = "static-jwk" }""",
            """{ type = "static-jwk", jwkFile = "/key.jwk" }""",
            """{ type = "static-jwk", jwkFile = "/key.jwk", jwk = { d = "secret-inline-key" } }""",
            """{ type = "static-jwk", jwk = "secret-inline-key" }""",
            """{ type = "static-jwk", jwk = {} }""",
            """{ type = "static-jwk", jwk = { d = "secret-inline-key" }, algorithm = "ES256" }""",
            """{ type = "x509-chain", privateKeyPemFile = "/key.pem", certificateChainPemFile = "/chain.pem" }""",
            """{ type = "x509-chain", privateKeyPem = "secret-inline-key", privateKeyPemFile = "/key.pem", certificateChainPem = ["chain"] }""",
            """{ type = "x509-chain", privateKeyPem = "secret-inline-key", certificateChainPem = ["chain"], certificateChainPemFile = "/chain.pem" }""",
            """{ type = "x509-chain", privateKeyPem = "secret-inline-key" }""",
            """{ type = "x509-chain", privateKeyPem = "", certificateChainPem = ["chain"] }""",
            """{ type = "x509-chain", privateKeyPem = "secret-inline-key", certificateChainPem = [] }""",
            """{ type = "x509-chain", privateKeyPem = "secret-inline-key", certificateChainPem = [" "] }""",
            """{ type = "x509-chain", privateKeyPem = "secret-inline-key", certificateChainPem = "chain" }""",
            """{ type = "key-reference" }""",
            """{ type = "key-reference", reference = " " }""",
            """{ type = "key-reference", reference = "key", x5cReferences = [] }""",
            """{ type = "key-reference", reference = "key", certificateChainPem = ["leaf"] }""",
            """{ type = "key-reference", reference = "key", x5cReferences = [" "] }""",
            """{ type = "key-reference", reference = "key", x5cReferences = "chain" }""",
            """{ type = "key-reference", reference = "key", privateKeyPem = "secret-inline-key" }""",
            """"secret-inline-key"""",
        )
        for (method in methods) {
            clearIssuer2TestEnvironment()
            val error = assertFails { loadServiceConfig("baseUrl = \"http://localhost\"\nsignedMetadata { signingMethod = $method }") }
            assertFalse(error.stackTraceToString().contains("secret-inline-key"))
            assertTrue(error.stackTraceToString().contains("signedMetadata"))
        }
    }

    @Test
    fun `unrelated configuration validation errors do not expose metadata signing secrets`() {
        val error = assertFails {
            loadServiceConfig("""
                baseUrl = "http://localhost"
                credentialEncryptionKey = ${hoconTripleQuoted(ED25519_KEY)}
                signedMetadata { signingMethod {
                    type = "static-jwk"
                    jwk = { kty = "EC", d = "secret-inline-key" }
                } }
            """.trimIndent())
        }
        assertFalse(error.stackTraceToString().contains("secret-inline-key"))
    }

    @Test
    fun `earlier draft configuration forms are rejected instead of falling back`() {
        for (block in listOf(
            "signedMetadata = {}",
            """signedMetadata { type = "jwk", jwk = { d = "secret-inline-key" } }""",
            """metadataSigning { privateKeyPemFile = "secret-inline-key", certificateChainPemFile = "/chain.pem" }""",
        )) {
            clearIssuer2TestEnvironment()
            val error = assertFails { loadServiceConfig("baseUrl = \"http://localhost\"\n$block") }
            assertFalse(error.stackTraceToString().contains("secret-inline-key"))
        }
    }

    @Test
    fun `service config decodes credential encryption key`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                credentialEncryptionKey = ${hoconTripleQuoted(CREDENTIAL_ENCRYPTION_KEY)}
            """.trimIndent(),
        )

        assertEquals(CREDENTIAL_ENCRYPTION_KEY, config.credentialEncryptionKey)
    }

    @Test
    fun `service config decodes batch credential issuance`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                batchCredentialIssuance {
                    batchSize = 4
                }
            """.trimIndent(),
        )

        assertEquals(4, config.batchCredentialIssuance?.batchSize)
    }

    @Test
    fun `startup loads preferred token StoredKey without rewriting config`() = kotlinx.coroutines.test.runTest {
        val legacyKey = JWKKey.generate(KeyType.secp256r1)
        val storedKey = V1KeyMigration().migrate(
            recordId = KeyId(legacyKey.getKeyId()),
            serialized = KeySerialization.serializeKeyToJson(legacyKey).jsonObject,
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
        val content = """
            baseUrl = "http://localhost:7002"
            ciTokenKey = ${hoconTripleQuoted(KeySerialization.serializeKey(legacyKey))}
            ciTokenStoredKey = ${hoconTripleQuoted(StoredKeyCodec.encodeToString(storedKey))}
        """.trimIndent()

        val config = loadServiceConfig(content)
        assertNotNull(OpenId4VciModule.resolveCrypto2TokenKey(config))
        assertEquals(content, Files.readString(tempFiles.last()))
    }

    @Test
    fun `startup migrates legacy token JWK only in memory`() = kotlinx.coroutines.test.runTest {
        val legacyKey = JWKKey.generate(KeyType.secp256r1)
        val content = """
            baseUrl = "http://localhost:7002"
            ciTokenKey = ${hoconTripleQuoted(KeySerialization.serializeKey(legacyKey))}
        """.trimIndent()

        val config = loadServiceConfig(content)
        assertNotNull(OpenId4VciModule.resolveCrypto2TokenKey(config))
        assertNull(config.ciTokenStoredKey)
        assertEquals(content, Files.readString(tempFiles.last()))
    }

    @Test
    fun `legacy positional constructor order remains available`() {
        val config = Issuer2ServiceConfig(
            "https://issuer.example",
            ED25519_KEY,
            null,
            false,
            null,
        )

        assertNull(config.ciTokenStoredKey)
    }

    @Test
    fun `service config rejects unsupported credential encryption key`() {
        assertFails {
            loadServiceConfig(
                """
                    baseUrl = "http://localhost:7002"
                    credentialEncryptionKey = ${hoconTripleQuoted(ED25519_KEY)}
                """.trimIndent(),
            )
        }
    }

    @Test
    fun `attestation challenge config supports omitted null defaults and custom lifetime`() {
        for ((block, lifetime) in listOf(
            "" to null,
            "challenge = null" to null,
            "challenge = {}" to 300L,
            "challenge { lifetimeSeconds = 42 }" to 42L,
        )) {
            clearIssuer2TestEnvironment()
            assertEquals(lifetime, loadServiceConfig(challengeServiceConfig(block)).attestationChallengeConfig()?.lifetimeSeconds)
        }
    }

    @Test
    fun `attestation challenge config rejects non-positive lifetime at startup`() {
        for (lifetime in listOf(0, -1)) {
            clearIssuer2TestEnvironment()
            assertFails { loadServiceConfig(challengeServiceConfig("challenge { lifetimeSeconds = $lifetime }")) }
        }
    }

    private fun challengeServiceConfig(block: String) = """
        baseUrl = "http://localhost:7002"
        clientAuthenticationConfig {
            supportedMethods = [{
                type = "client-attestation"
                $block
                config { verificationMethod {
                    type = "static-jwk"
                    jwk { kty = "EC", crv = "P-256", x = "x", y = "y" }
                } }
            }]
        }
    """.trimIndent()

    @Test
    fun `service config decodes static jwk client attestation from client authentication config`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                clientAuthenticationConfig {
                    supportedMethods = [
                        {
                            type = "preauth-anonymous"
                        },
                        {
                            type = "client-attestation"
                            config {
                                verificationMethod {
                                    type = "static-jwk"
                                    jwk {
                                        kty = "EC"
                                        crv = "P-256"
                                        x = "x"
                                        y = "y"
                                    }
                                }
                            }
                        }
                    ]
                }
            """.trimIndent(),
        )

        val method = assertIs<ClientAttestationVerificationMethod.StaticJwk>(
            config.clientAttestationConfig()?.verificationMethod,
        )
        assertEquals("EC", method.jwk["kty"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, config.supportsPreAuthAnonymous())
    }

    @Test
    fun `service config decodes x509 chain client attestation from client authentication config`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                clientAuthenticationConfig {
                    supportedMethods = [
                        {
                            type = "client-attestation"
                            config {
                                verificationMethod {
                                    type = "x509-chain"
                                    trustedRootCertificatesPem = [
                                        "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
                                    ]
                                }
                            }
                        }
                    ]
                }
            """.trimIndent(),
        )

        val method = assertIs<ClientAttestationVerificationMethod.X509Chain>(
            config.clientAttestationConfig()?.verificationMethod,
        )
        assertEquals(1, method.trustedRootCertificatesPem.size)
        assertEquals(false, config.supportsPreAuthAnonymous())
    }

    @Test
    fun `service config decodes the attestation trust resolver without logging header values`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                attestationTrustResolver {
                    resolveCertificateChainUrl = "https://registry.example/trust-registry/resolve/certificate-chain"
                    headers { Authorization = "Bearer synthetic-token" }
                }
            """.trimIndent(),
        )

        val resolver = assertNotNull(config.attestationTrustResolver)
        assertEquals("https://registry.example/trust-registry/resolve/certificate-chain", resolver.resolveCertificateChainUrl)
        assertEquals(mapOf("Authorization" to "Bearer synthetic-token"), resolver.headers)
        assertFalse("synthetic-token" in config.toString())
        assertNotNull(OpenId4VciModule.createAttestationTrustEvaluator(config))
    }

    @Test
    fun `startup fails when x509 trust registry client attestation has no resolver`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                clientAuthenticationConfig {
                    supportedMethods = [
                        {
                            type = "client-attestation"
                            config {
                                verificationMethod {
                                    type = "x509-trust-registry"
                                    expectedEntityTypes = ["WALLET_PROVIDER"]
                                }
                            }
                        }
                    ]
                }
            """.trimIndent(),
        )

        val method = assertIs<ClientAttestationVerificationMethod.X509TrustRegistry>(
            config.clientAttestationConfig()?.verificationMethod,
        )
        assertEquals(setOf(TrustedEntityType.WALLET_PROVIDER), method.expectedEntityTypes)
        val error = assertFails { OpenId4VciModule.createAttestationTrustEvaluator(config) }
        assertTrue("attestationTrustResolver" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `service config decodes preauth anonymous without client attestation`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                clientAuthenticationConfig {
                    supportedMethods = [
                        {
                            type = "preauth-anonymous"
                        }
                    ]
                }
            """.trimIndent(),
        )

        assertNull(config.clientAttestationConfig())
        assertEquals(true, config.supportsPreAuthAnonymous())
    }

    @Test
    fun `service config reads pre-authorized code overrides from HOCON`() {
        val config = loadServiceConfig(
            """
                baseUrl = "http://localhost:7002"
                preAuthorizedCode {
                    defaultLifetimeSeconds = 40
                    maxLifetimeSeconds = 60
                    maxFailedTxCodeAttempts = 2
                }
            """.trimIndent(),
        )
        assertEquals(40L, config.preAuthorizedCode.defaultLifetimeSeconds)
        assertEquals(60L, config.preAuthorizedCode.maxLifetimeSeconds)
        assertEquals(2, config.preAuthorizedCode.maxFailedTxCodeAttempts)
    }

    private fun loadServiceConfig(content: String): Issuer2ServiceConfig {
        registerIssuer2ConfigDecoders()
        val configFile = Files.createTempFile("issuer-service", ".conf")
        tempFiles.add(configFile)
        Files.writeString(configFile, content)

        System.setProperty("config.file.issuer-service", configFile.toString())
        ConfigManager.registerConfig("issuer-service", Issuer2ServiceConfig::class)
        ConfigManager.loadConfig(ConfigManager.ConfigData("issuer-service", Issuer2ServiceConfig::class), emptyArray()).getOrThrow()

        return ConfigManager.getConfig()
    }

    private fun hoconTripleQuoted(value: String): String =
        "\"\"\"$value\"\"\""

    private companion object {
        const val CREDENTIAL_ENCRYPTION_KEY =
            """{"type":"jwk","jwk":{"kty":"EC","d":"ZSHgIcRvbwV9s224kHUaFqkEPShCAdwXocGl_w3M42Q","crv":"P-256","kid":"issuer2-credential-encryption-key","x":"GWKpdL3jPoPJ5wKgSA-jxS2jgp-ZUDE6sIQbeB86vF0","y":"F3xAwH96_xVciV7mFQslU_eRQgP-5pSZiNf8bjMoGfo"}}"""

        const val ED25519_KEY =
            """{"type":"jwk","jwk":{"kty":"OKP","crv":"Ed25519","d":"LjxmEnd5oC7hFabwjKQFyeIgMG0OVZ_EBZQ0ZTKBZQs","x":"UDiPRbt76NoaAye5AonMirL7jjTKppMSzAXH0ZwuenU"}}"""
    }
}
