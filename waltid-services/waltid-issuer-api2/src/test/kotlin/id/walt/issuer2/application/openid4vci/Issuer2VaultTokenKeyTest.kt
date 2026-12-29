package id.walt.issuer2.application.openid4vci

import id.walt.commons.persistence.InMemoryPersistence
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.kms.vault.VaultTransitKeyProvider
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.repository.openid4vci.ConfiguredAuthorizationCodeRepository
import id.walt.issuer2.repository.openid4vci.ConfiguredPreAuthorizedCodeRepository
import id.walt.openid4vci.core.DefaultOAuth2Provider
import id.walt.openid4vci.proofs.CredentialNonceBinding
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.proofs.CredentialNonceValidationResult
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.refresh.InMemoryRefreshTokenRepository
import id.walt.issuer2.repository.IssuanceSessionRepository
import id.walt.issuer2.service.CredentialProfileService
import id.walt.issuer2.service.IssuanceSessionService
import id.walt.issuer2.service.openid4vci.IssuerTypeMetadataCatalogue
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.issuer2.testsupport.createIssuer2ClientAttestationTestMaterial
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeConfig
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIf
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * issuer-api2's token key in Vault Transit, against a real Vault.
 *
 * The engine runs under a token whose policy grants only `read` on `transit/keys/<key>` and `update` on
 * `transit/sign/<key>`, and no `verify`. The key is rotated once and pinned to version 1, so a test that passes is
 * signing at the pinned version, not the latest.
 *
 * Runs against a real Vault (VAULT_ADDR / VAULT_TOKEN, defaulting to the waltid-crypto README's dev server) and is
 * skipped unless that Vault accepts the token.
 */
@EnabledIf("isVaultAvailable")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Issuer2VaultTokenKeyTest {

    private val keyName = "token-key-${System.nanoTime()}"
    private val policyName = "$keyName-engine"
    private lateinit var engineToken: String
    private lateinit var config: Issuer2ServiceConfig
    private val catalogues = mutableListOf<IssuerTypeMetadataCatalogue>()
    private lateinit var pinnedPublicKey: PublicKey
    private lateinit var latestPublicKey: PublicKey

    @BeforeAll
    fun createRotatedKeyAndAnEngineToken() = runBlocking {
        vault(HttpMethod.Post, "transit/keys/$keyName", """{"type":"ecdsa-p256","exportable":false}""")
        vault(HttpMethod.Post, "transit/keys/$keyName/config", """{"deletion_allowed":true}""")
        vault(HttpMethod.Post, "transit/keys/$keyName/rotate")
        val keys = vault(HttpMethod.Get, "transit/keys/$keyName").getValue("data").jsonObject.getValue("keys").jsonObject
        pinnedPublicKey = pem(keys.getValue("1").jsonObject.getValue("public_key").jsonPrimitive.content)
        latestPublicKey = pem(keys.getValue("2").jsonObject.getValue("public_key").jsonPrimitive.content)

        val policy = """
            path "transit/keys/$keyName" { capabilities = ["read"] }
            path "transit/sign/$keyName" { capabilities = ["create", "update"] }
        """.trimIndent()
        vault(HttpMethod.Put, "sys/policies/acl/$policyName", Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("policy", policy) }))
        engineToken = vault(HttpMethod.Post, "auth/token/create", """{"policies":["$policyName"],"no_default_policy":true,"ttl":"10m"}""")
            .getValue("auth").jsonObject.getValue("client_token").jsonPrimitive.content

        config = Issuer2ServiceConfig(baseUrl = "https://issuer.example", ciTokenKey = tokenKey(keyVersion = 1))
    }

    @AfterAll
    fun deleteKeyAndPolicy() = runBlocking {
        catalogues.forEach { it.close() }
        runCatching { vault(HttpMethod.Delete, "transit/keys/$keyName") }
        runCatching { vault(HttpMethod.Delete, "sys/policies/acl/$policyName") }
        Unit
    }

    @Test
    fun `a pinned tse token key becomes a Vault-backed crypto2 key at its pinned version`() = runTest {
        val signingKey = assertNotNull(OpenId4VciModule.resolveCrypto2TokenKey(config))
        val managed = assertIs<ManagedKey>(signingKey.key)

        assertEquals(VaultTransitKeyProvider.ID, managed.storedKey.provider)
        assertEquals(JwsAlgorithm.ES256, signingKey.algorithm)
        val recorded = assertNotNull(managed.storedKey.publicKey).data.toByteArray()
        assertTrue(recorded.contentEquals(pinnedPublicKey.encoded), "the record holds version 1's public key")
    }

    @Test
    fun `tokens sign in Vault at the pinned version and verify in process`() = runTest {
        val signingKey = assertNotNull(OpenId4VciModule.resolveCrypto2TokenKey(config))
        val verificationKey = VaultTransitTokenKey.verificationKey(signingKey)
        val token = CompactJws.sign("""{"sub":"subject-1"}""".encodeToByteArray(), signingKey.key, signingKey.algorithm)

        assertFalse(verificationKey.key is ManagedKey, "verification must not go to the KMS")
        CompactJws.verify(token, verificationKey.key, verificationKey.allowedAlgorithms)
        assertTrue(es256Verifies(token, pinnedPublicKey), "the signature verifies under version 1, as Vault publishes it")
        assertFalse(es256Verifies(token, latestPublicKey), "and not under the latest version")
    }

    @Test
    fun `the module's c_nonce signs in Vault and validates without a Vault verify grant`() = runTest {
        val module = module()
        val binding = CredentialNonceBinding(
            credentialIssuer = "https://issuer.example/openid4vc",
            credentialEndpoint = "https://issuer.example/openid4vc/credential",
            nonceEndpoint = "https://issuer.example/openid4vc/nonce",
        )
        val nonce = module.credentialNonceService.issue(binding).nonce

        assertNotNull(module.crypto2TokenSigningKey, "the module took the crypto2 path")
        assertTrue(es256Verifies(nonce, pinnedPublicKey), "the nonce JWT was signed by version 1 in Vault")
        assertEquals(CredentialNonceValidationResult.VALID, module.credentialNonceService.validate(nonce, binding))
    }

    @Test
    fun `the module's access and refresh tokens sign in Vault and verify without a Vault verify grant`() = runTest {
        // The module's own issuers and verifiers, as its token endpoint and /credential use them: a verifier that went
        // back to the Vault key's own verify would be refused under this policy, and both checks below would fail.
        val module = module()
        val provider = assertIs<DefaultOAuth2Provider>(module.oauth2Provider).config
        val now = Clock.System.now()

        val accessToken = provider.accessTokenIssuer.issue(
            mapOf(
                JwtPayloadClaims.ISSUER to "https://issuer.example",
                JwtPayloadClaims.SUBJECT to "subject-1",
                JwtPayloadClaims.AUDIENCE to "client",
                JwtPayloadClaims.EXPIRATION to now.epochSeconds + 60,
            )
        )
        assertTrue(es256Verifies(accessToken, pinnedPublicKey), "the access token was signed by version 1 in Vault")
        val accessVerifier = assertNotNull(provider.accessTokenVerifier)
        assertEquals("subject-1", accessVerifier.verify(accessToken, "https://issuer.example", "client").getValue(JwtPayloadClaims.SUBJECT).jsonPrimitive.content)

        val refreshToken = provider.refreshTokenIssuer.issue(
            RefreshTokenGenerationRequest(
                issuer = "https://issuer.example",
                subject = "subject-1",
                clientId = "client",
                scopes = setOf("credential"),
                expiresAt = now + 5.minutes,
                sessionId = "session",
                issuedAt = now,
            )
        )
        assertTrue(es256Verifies(refreshToken, pinnedPublicKey), "the refresh token was signed by version 1 in Vault")
        assertEquals("subject-1", provider.refreshTokenVerifier.verify(refreshToken, "https://issuer.example", "client").subject)
    }

    @Test
    fun `the module's attestation challenge signs in Vault and validates without a Vault verify grant`() = runTest {
        val auth = createIssuer2ClientAttestationTestMaterial().clientAuthenticationConfig
        val withChallenges = auth.copy(supportedMethods = listOf(
            assertNotNull(auth.clientAttestationMethod()).copy(challenge = AttestationChallengeConfig(300)),
        ))
        val challenges = assertNotNull(module(config.copy(clientAuthenticationConfig = withChallenges)).attestationChallengeService)
        val challenge = challenges.issue("https://issuer.example/openid4vci")

        assertTrue(es256Verifies(challenge, pinnedPublicKey), "the challenge JWT was signed by version 1 in Vault")
        assertTrue(challenges.validate(challenge, "https://issuer.example/openid4vci"))
    }

    @Test
    fun `the Vault key's own verifier is refused under the engine's policy`() = runTest {
        // Why verification stays in process: the policy grants no transit/verify, so the remote verifier fails.
        val signingKey = assertNotNull(OpenId4VciModule.resolveCrypto2TokenKey(config))
        val token = CompactJws.sign("{}".encodeToByteArray(), signingKey.key, signingKey.algorithm)
        assertFailsWith<Exception> {
            val (input, signature) = token.substringBeforeLast('.') to token.substringAfterLast('.')
            assertNotNull(signingKey.key.capabilities.verifier).verify(
                input.encodeToByteArray(),
                Base64.getUrlDecoder().decode(signature),
                signingKey.algorithm.toSignatureAlgorithm(),
            )
        }
    }

    @Test
    fun `the JWKS lists the token key under its kid, and signed metadata verifies against it`() = runTest {
        val signingKey = assertNotNull(OpenId4VciModule.resolveCrypto2TokenKey(config))
        val metadata = metadataService(signingKey)

        val jwks = metadata.listJwks().getValue("keys").jsonArray.map { it.jsonObject }
        val tokenJwk = jwks.single { it["kid"]?.jsonPrimitive?.content == signingKey.keyId }
        assertEquals("EC", tokenJwk.getValue("kty").jsonPrimitive.content)
        assertNull(tokenJwk["d"], "public material only")

        val signed = metadata.getSignedCredentialIssuerMetadata()
        assertEquals(signingKey.keyId, CompactJws.decodeUnverified(signed).protectedHeader.getValue("kid").jsonPrimitive.content)
        assertTrue(es256Verifies(signed, pinnedPublicKey))
    }

    @Test
    fun `an unpinned tse token key keeps the legacy path`() = runTest {
        assertNull(OpenId4VciModule.resolveCrypto2TokenKey(config.copy(ciTokenKey = tokenKey(keyVersion = null))))
    }

    private fun module(config: Issuer2ServiceConfig = this.config) = OpenId4VciModule.create(
        config = config,
        authorizationCodeRepository = ConfiguredAuthorizationCodeRepository(),
        preAuthorizedCodeRepository = ConfiguredPreAuthorizedCodeRepository(),
        parRepository = InMemoryPARRepository(),
        refreshTokenRepository = InMemoryRefreshTokenRepository(),
        metadataResolver = typeMetadata(config, Issuer2MetadataConfig()),
    )

    private fun typeMetadata(config: Issuer2ServiceConfig, metadataConfig: Issuer2MetadataConfig) =
        IssuerTypeMetadataCatalogue(config, metadataConfig, InMemoryPersistence("types", Duration.INFINITE)).also(catalogues::add)

    private fun tokenKey(keyVersion: Int?): String = Json.encodeToString(JsonObject.serializer(), buildJsonObject {
        put("type", "tse")
        put("server", "$vaultAddr/v1/transit")
        put("id", keyName)
        putJsonObject("auth") { put("accessKey", engineToken) }
        keyVersion?.let { put("keyVersion", it) }
    })

    private fun metadataService(signingKey: id.walt.openid4vci.tokens.jwt.Crypto2JwtSigningKey): MetadataService {
        val metadataConfig = Issuer2MetadataConfig()
        return MetadataService(
            serviceConfig = config,
            metadataConfig = metadataConfig,
            profileService = CredentialProfileService(profilesConfig = Issuer2ProfilesConfig(), metadataConfig = metadataConfig),
            sessionService = IssuanceSessionService(NoSessions),
            typeMetadata = typeMetadata(config, metadataConfig),
            crypto2TokenSigningKey = signingKey,
        )
    }

    private object NoSessions : IssuanceSessionRepository {
        override suspend fun save(session: IssuanceSession): IssuanceSession = session
        override suspend fun get(sessionId: String): IssuanceSession? = null
        override suspend fun list(): List<IssuanceSession> = emptyList()
        override suspend fun remove(sessionId: String) = Unit
        override suspend fun take(sessionId: String): IssuanceSession? = null
    }

    /** An independent check: the JDK's ES256 over the JWS signing input, with the P1363 signature JOSE uses. */
    private fun es256Verifies(jws: String, publicKey: PublicKey): Boolean = Signature.getInstance("SHA256withECDSAinP1363Format").run {
        initVerify(publicKey)
        update(jws.substringBeforeLast('.').encodeToByteArray())
        verify(Base64.getUrlDecoder().decode(jws.substringAfterLast('.')))
    }

    private fun pem(pem: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(Base64.getMimeDecoder().decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString("")))
    )

    private suspend fun vault(method: HttpMethod, path: String, body: String? = null): JsonObject = HttpClient().use { client ->
        val response = client.request("$vaultAddr/v1/$path") {
            this.method = method
            header("X-Vault-Token", vaultToken)
            body?.let { contentType(ContentType.Application.Json); setBody(it) }
        }
        check(response.status.isSuccess()) { "$method $path returned ${response.status}" }
        response.bodyAsText().takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
    }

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
