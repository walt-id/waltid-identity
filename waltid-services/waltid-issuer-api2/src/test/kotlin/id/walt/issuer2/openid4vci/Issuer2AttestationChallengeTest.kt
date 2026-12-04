@file:Suppress("DEPRECATION")

package id.walt.issuer2.openid4vci

import kotlin.time.Instant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.WebConfig
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.JwsUtils.decodeJws
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.migration.v1.V1KeyMigration
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.issuer2.application.openid4vci.OpenId4VciModule
import id.walt.issuer2.config.*
import id.walt.issuer2.controller.Issuer2RouteSurface
import id.walt.issuer2.controller.OpenId4VciController
import id.walt.issuer2.controller.openapi.OpenId4VciRoutesDocs
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.notifications.IssuanceNotificationService
import id.walt.issuer2.repository.IssuanceSessionRepository
import id.walt.issuer2.service.CredentialOfferService
import id.walt.issuer2.service.CredentialProfileService
import id.walt.issuer2.service.IssuanceSessionService
import id.walt.issuer2.service.openid4vci.IssuerTypeMetadataCatalogue
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.issuer2.service.openid4vci.OpenId4VciProtocolService
import id.walt.issuer2.testsupport.*
import id.walt.issuer2.web.plugins.configureHTTP
import id.walt.issuer2.web.plugins.configureMonitoring
import id.walt.ktornotifications.SseNotifier
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.clientauth.ClientAuthenticationMethodConfig
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeConfig
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeService
import id.walt.openid4vci.clientauth.attestation.challenge.JwtAttestationChallengeService
import id.walt.openid4vci.metadata.issuer.signing.MetadataSigningMethod
import id.walt.openid4vci.metadata.issuer.signing.SignedMetadataConfig
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssueRequest
import id.walt.openid4vci.proofs.CredentialNonceBinding
import id.walt.openid4vci.proofs.CredentialNonceValidationResult
import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.pkce.Pkce
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.preauthorized.InMemoryPreAuthorizedCodeRepository
import id.walt.openid4vci.repository.refresh.InMemoryRefreshTokenRepository
import id.walt.openid4vci.tokens.jwt.JwtSigningKeyResolver
import id.walt.openid4vci.tokens.jwt.JwtVerificationKeyResolver
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class Issuer2AttestationChallengeTest {
    private val catalogues = mutableListOf<IssuerTypeMetadataCatalogue>()

    @AfterEach
    fun clear() {
        try {
            catalogues.forEach { it.close() }
        } finally {
            clearIssuer2TestEnvironment()
        }
    }

    @Test
    fun `token endpoint applies the configured code lifetime and rejects records without issuance time`() = testApplication {
        val fixture = fixture(enabled = false, codeLifetimeSeconds = 15)
        val client = install(fixture)
        suspend fun exchange(code: String) = client.token(fixture, Parameters.build {
            append("grant_type", "authorization_code")
            append("client_id", "wallet")
            append("redirect_uri", REDIRECT)
            append("code", code)
        }, null)

        for (age in listOf(16.seconds, null)) {
            val code = fixture.authorizationCode()
            val record = assertIs<DefaultAuthorizationCodeRecord>(fixture.codes.get(AuthorizationGrant.idFor(code))?.record)
            val issuedAt = assertNotNull(record.issuedAt)
            assertEquals(15.seconds, record.expiresAt - issuedAt)
            val freshCode = "$code-aged"
            fixture.codes.save(AuthorizationGrant(record.copy(code = freshCode, issuedAt = age?.let { issuedAt - it })))
            val response = exchange(freshCode)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("invalid_grant", response.body<JsonObject>().string("error"))
        }
        exchange(fixture.authorizationCode()).assertToken()
    }

    @Test
    fun `fresh code for an expired or evicted issuance session returns invalid grant`() = testApplication {
        val fixture = fixture(enabled = false)
        val client = install(fixture)
        for (evicted in listOf(false, true)) {
            val code = fixture.authorizationCode()
            val session = fixture.sessions.listSessions().single()
            if (evicted) fixture.sessions.removeSession(session.sessionId)
            else fixture.sessions.saveSession(session.copy(expiresAt = Clock.System.now() - 1.seconds))

            val response = client.token(fixture, Parameters.build {
                append("grant_type", "authorization_code")
                append("client_id", "wallet")
                append("redirect_uri", REDIRECT)
                append("code", code)
            }, null)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            val body = response.body<JsonObject>()
            assertEquals("invalid_grant", body.string("error"))
            assertNull(body["access_token"])
            assertNull(body["refresh_token"])
            if (!evicted) fixture.sessions.removeSession(session.sessionId)
        }
    }

    @Test
    fun `PKCE token exchange is enforced by the provider through HTTP`() = testApplication {
        val fixture = fixture(enabled = false)
        val client = install(fixture)
        val verifier = OpenId4VciRoutesDocs.PKCE_VERIFIER_EXAMPLE
        val cases = listOf(
            listOf(verifier) to null,
            null to "invalid_grant",
            listOf(verifier, "") to "invalid_request",
            listOf("") to "invalid_grant",
            listOf("", "") to "invalid_request",
            listOf("x".repeat(43)) to "invalid_grant",
            listOf("é".repeat(43)) to "invalid_grant",
        )
        for ((values, expectedError) in cases) {
            val code = fixture.authorizationCode(verifier)
            val response = client.token(fixture, Parameters.build {
                append("grant_type", "authorization_code"); append("client_id", "wallet")
                append("redirect_uri", REDIRECT); append("code", code)
                values?.forEach { append("code_verifier", it) }
            }, null)
            if (expectedError == null) response.assertToken() else {
                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                assertEquals(expectedError, response.body<JsonObject>().string("error"))
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            }
        }
    }

    @Test
    fun `empty PKCE values are omitted by token and PAR endpoints`() = testApplication {
        val fixture = fixture(enabled = false)
        val client = install(fixture)
        val code = fixture.authorizationCode()
        client.token(fixture, Parameters.build {
            append("grant_type", "authorization_code"); append("client_id", "wallet")
            append("redirect_uri", REDIRECT); append("code", code); append("code_verifier", "")
        }, null).assertToken()
        val par = client.par(fixture, null, Parameters.build {
            appendAll(parParameters()); append("code_challenge", ""); append("code_challenge_method", "")
        })
        assertEquals(HttpStatusCode.Created, par.status, par.bodyAsText())
        assertNotNull(par.body<JsonObject>()["request_uri"])
    }

    @Test
    fun `configured PKCE requirement rejects missing challenges and accepts S256 through HTTP`() = testApplication {
        val fixture = fixture(enabled = false, requirePkce = true)
        val client = install(fixture)
        for (emptyPkce in listOf(false, true)) {
            val parameters = Parameters.build {
                appendAll(parParameters())
                if (emptyPkce) {
                    append("code_challenge", ""); append("code_challenge_method", "")
                }
            }
            val authorization = client.get("/openid4vci/authorize") {
                parameters.forEach { name, values -> values.forEach { parameter(name, it) } }
            }
            assertEquals(HttpStatusCode.BadRequest, authorization.status, authorization.bodyAsText())
            assertEquals("invalid_request", authorization.body<JsonObject>().string("error"))
            assertEquals("PKCE code_challenge is required", authorization.body<JsonObject>().string("error_description"))
            assertEquals("no-store", authorization.headers[HttpHeaders.CacheControl])
            val par = client.par(fixture, null, parameters)
            assertEquals(HttpStatusCode.BadRequest, par.status, par.bodyAsText())
            assertEquals("invalid_request", par.body<JsonObject>().string("error"))
            assertEquals("PKCE code_challenge is required", par.body<JsonObject>().string("error_description"))
        }

        val verifier = OpenId4VciRoutesDocs.PKCE_VERIFIER_EXAMPLE
        val code = fixture.authorizationCode(verifier)
        val token = client.token(fixture, Parameters.build {
            append("grant_type", "authorization_code"); append("client_id", "wallet")
            append("redirect_uri", REDIRECT); append("code", code); append("code_verifier", verifier)
        }, null).assertToken()
        client.token(fixture, Parameters.build {
            append("grant_type", "refresh_token"); append("client_id", "wallet")
            append("refresh_token", token.string("refresh_token"))
        }, null).assertToken()
        val preAuthorizedCode = fixture.preAuthorizedCode("wallet")
        client.token(fixture, Parameters.build {
            append("grant_type", "urn:ietf:params:oauth:grant-type:pre-authorized_code")
            append("client_id", "wallet"); append("pre-authorized_code", preAuthorizedCode)
        }, null).assertToken()
    }

    @Test
    fun `PKCE downgrade and invalid PAR challenge are rejected through HTTP`() = testApplication {
        val fixture = fixture(enabled = false)
        val client = install(fixture)
        val code = fixture.authorizationCode()
        val response = client.token(fixture, Parameters.build {
            append("grant_type", "authorization_code"); append("client_id", "wallet")
            append("redirect_uri", REDIRECT); append("code", code)
            append("code_verifier", "x".repeat(43))
        }, null)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertEquals("invalid_grant", response.body<JsonObject>().string("error"))
        val headers = fixture.headers(null)
        val par = client.submitForm("/openid4vci/par", Parameters.build {
            appendAll(parParameters()); append("code_challenge", "bad"); append("code_challenge_method", "S256")
        }) {
            header(ClientAttestationHeaders.CLIENT_ATTESTATION, headers.attestationJwt)
            header(ClientAttestationHeaders.CLIENT_ATTESTATION_POP, headers.popJwt)
        }
        assertEquals(HttpStatusCode.BadRequest, par.status, par.bodyAsText())
        assertEquals("invalid_request", par.body<JsonObject>().string("error"))
    }

    @Test
    fun `production module starts with challenges and includes endpoint in signed discovery`() = testApplication {
        val material = createIssuer2ClientAttestationTestMaterial()
        val metadataKey = JWKKey.generate(KeyType.secp256r1)
        val signing = SignedMetadataConfig(MetadataSigningMethod.StaticJwk(metadataKey.exportJWKObject()))
        installIssuer2WithConfigFiles(configureServiceConfig = {
            it.copy(clientAuthenticationConfig = material.withChallenges(), signedMetadata = signing)
        })
        val client = apiClient()
        val response = client.post("/openid4vci/challenge")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val challenge = response.body<JsonObject>().string("attestation_challenge")
        val metadata = client.get("/.well-known/oauth-authorization-server/openid4vci").body<JsonObject>()
        val endpoint = metadata.string("issuer") + "/challenge"
        assertEquals(endpoint, metadata.string("challenge_endpoint"))
        val signedMetadata = metadata.string("signed_metadata")
        assertTrue(metadataKey.getPublicKey().verifyJws(signedMetadata).isSuccess)
        assertEquals(endpoint, signedMetadata.decodeJws().payload.string("challenge_endpoint"))
        assertEquals(metadata.string("issuer"), challenge.decodeJws().payload.string("iss"))
    }

    @Test
    fun `challenge endpoint is mounted once for either protocol surface but absent for metadata only`() {
        for (surfaces in listOf(
            Issuer2RouteSurface.all,
            Issuer2RouteSurface.preAuthorizedCodeOnly,
            setOf(Issuer2RouteSurface.AUTHORIZATION_CODE),
            setOf(Issuer2RouteSurface.METADATA),
        )) testApplication {
            val fixture = fixture()
            val client = install(fixture, surfaces)
            val response = client.post("/openid4vci/challenge") { header(HttpHeaders.Origin, "https://wallet.example") }
            if (surfaces == setOf(Issuer2RouteSurface.METADATA)) {
                assertEquals(HttpStatusCode.NotFound, response.status)
            } else {
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
                assertTrue(response.headers[HttpHeaders.AccessControlExposeHeaders].orEmpty()
                    .contains(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE, ignoreCase = true))
                assertTrue(fixture.challenges.validate(response.body<JsonObject>().string("attestation_challenge"), fixture.issuer))
            }
        }
    }

    @Test
    fun `disabled challenges are neither issued nor advertised and do not require challenge authentication`() = testApplication {
        val fixture = fixture(enabled = false)
        assertNull(fixture.module.attestationChallengeService)
        assertNull(fixture.metadata.getAuthorizationServerMetadata().challengeEndpoint)
        val client = install(fixture)
        assertEquals(HttpStatusCode.NotFound, client.post("/openid4vci/challenge").status)
        assertEquals(HttpStatusCode.Created, client.par(fixture, null).status)
    }

    @Test
    fun `PAR token and refresh reuse challenges and retry without consuming authorization grants`() = testApplication {
        val fixture = fixture()
        val client = install(fixture)
        val challenge = client.par(fixture, null).assertChallengeError(fixture)
        assertEquals(HttpStatusCode.Created, client.par(fixture, challenge).status)
        for (invalid in listOf("malformed", fixture.expiredChallenge())) {
            assertNotEquals(challenge, client.par(fixture, invalid).assertChallengeError(fixture))
        }
        assertEquals(HttpStatusCode.Created, client.par(fixture, challenge).status)
        val code = fixture.authorizationCode()
        val parameters = Parameters.build {
            append("grant_type", "authorization_code")
            append("client_id", "wallet")
            append("redirect_uri", REDIRECT)
            append("code", code)
        }
        for (invalid in listOf(null, "malformed", fixture.expiredChallenge())) {
            client.token(fixture, parameters, invalid).assertChallengeError(fixture)
            assertEquals(0, fixture.codeConsumptions)
        }
        val token = client.token(fixture, parameters, challenge).assertToken()
        assertEquals(1, fixture.codeConsumptions)
        val refresh = Parameters.build {
            append("grant_type", "refresh_token")
            append("client_id", "wallet")
            append("refresh_token", token.string("refresh_token"))
        }
        for (invalid in listOf(null, "malformed")) {
            client.token(fixture, refresh, invalid).assertChallengeError(fixture)
        }
        val replacement = client.token(fixture, refresh, fixture.expiredChallenge()).assertChallengeError(fixture)
        assertNotEquals(challenge, replacement)
        val refreshed = client.token(fixture, refresh, challenge).assertToken()
        // A rejection's replacement challenge is also accepted with a freshly signed PoP.
        client.token(fixture, Parameters.build {
            append("grant_type", "refresh_token")
            append("client_id", "wallet")
            append("refresh_token", refreshed.string("refresh_token"))
        }, replacement).assertToken()
    }

    @Test
    fun `authenticated preauthorized code survives invalid challenges while anonymous access remains explicit`() = testApplication {
        val fixture = fixture(anonymous = true)
        val client = install(fixture)
        val code = fixture.preAuthorizedCode("wallet")
        val parameters = Parameters.build {
            append("grant_type", "urn:ietf:params:oauth:grant-type:pre-authorized_code")
            append("client_id", "wallet")
            append("pre-authorized_code", code)
        }
        val otherKey = JWKKey.generate(KeyType.secp256r1)
        val wrongSignature = JwtAttestationChallengeService(
            JwtSigningKeyResolver { otherKey }, JwtVerificationKeyResolver { otherKey },
        ).issue(fixture.issuer)
        val nonce = fixture.module.credentialNonceService.issue(fixture.nonceBinding).nonce
        var challenge: String? = null
        for (invalid in listOf(null, "malformed", fixture.expiredChallenge(),
            fixture.challenges.issue("https://other.example/openid4vci"), wrongSignature, nonce)) {
            challenge = client.token(fixture, parameters, invalid).assertChallengeError(fixture)
            assertNotNull(fixture.preAuthorizedCodes.get(code))
        }
        client.token(fixture, parameters, challenge).assertToken()
        assertNull(fixture.preAuthorizedCodes.get(code))
        val anonymousCode = fixture.preAuthorizedCode(null)
        client.submitForm("/openid4vci/token", Parameters.build {
            append("grant_type", "urn:ietf:params:oauth:grant-type:pre-authorized_code")
            append("pre-authorized_code", anonymousCode)
        }).assertToken()
    }

    @Test
    fun `replay store failure returns server error without issuing tokens`() = testApplication {
        val fixture = fixture(proofReplayRepository = ProofReplayRepository { _, _, _, _ ->
            error("Private replay store failure")
        })
        val client = install(fixture)
        val code = fixture.preAuthorizedCode("wallet")
        val response = client.token(fixture, Parameters.build {
            append("grant_type", "urn:ietf:params:oauth:grant-type:pre-authorized_code")
            append("client_id", "wallet")
            append("pre-authorized_code", code)
        }, fixture.challenges.issue(fixture.issuer))

        assertEquals(HttpStatusCode.InternalServerError, response.status)
        val error = response.body<JsonObject>()
        assertEquals("server_error", error.string("error"))
        assertEquals("Client attestation replay protection is unavailable", error.string("error_description"))
        assertNull(error["access_token"])
        assertNull(error["refresh_token"])
        assertNotNull(fixture.preAuthorizedCodes.get(code))
    }

    @Test
    fun `ordinary authentication failures retain invalid client and anonymous requests are rejected by default`() = testApplication {
        val fixture = fixture()
        val client = install(fixture)
        val missing = client.submitForm("/openid4vci/par", parParameters())
        assertEquals(HttpStatusCode.Unauthorized, missing.status)
        assertEquals("invalid_client", missing.body<JsonObject>().string("error"))
        assertNull(missing.headers[ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE])
        val invalid = client.submitForm("/openid4vci/par", parParameters()) {
            header(ClientAttestationHeaders.CLIENT_ATTESTATION, "broken")
            header(ClientAttestationHeaders.CLIENT_ATTESTATION_POP, "broken")
        }
        assertEquals(HttpStatusCode.Unauthorized, invalid.status)
        assertEquals("invalid_client", invalid.body<JsonObject>().string("error"))
        assertNull(invalid.headers[ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE])
        val code = fixture.preAuthorizedCode(null)
        val anonymous = client.submitForm("/openid4vci/token", Parameters.build {
            append("grant_type", "urn:ietf:params:oauth:grant-type:pre-authorized_code")
            append("pre-authorized_code", code)
        })
        assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
        assertNotNull(fixture.preAuthorizedCodes.get(code))
    }

    @Test
    fun `challenge failures are sanitized and cancellation propagates without session events`() = runTest {
        val fixture = fixture()
        val events = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)
        val requestId = UUID.randomUUID().toString()
        val failed = fixture.protocol(challengeService { error("private signing details") }).processChallengeRequest(requestId)
        assertEquals(500, failed.status)
        assertEquals(buildJsonObject {
            put("error", "server_error")
            put("error_description", "Client attestation challenge service is unavailable")
        }, failed.payload)
        assertEquals("no-store", failed.headers[HttpHeaders.CacheControl])
        assertFailsWith<CancellationException> {
            fixture.protocol(challengeService { throw CancellationException("cancelled") }).processChallengeRequest(requestId)
        }
        assertFailsWith<NotFoundException> { fixture.protocol(null).processChallengeRequest(requestId) }
        fixture.protocol().processChallengeRequest(requestId)
        assertTrue(events.replayCache.none { it.requestId == requestId })
    }

    @Test
    fun `challenge signing failure maps to HTTP server error`() = testApplication {
        val fixture = fixture()
        val client = install(fixture, challengeService = challengeService { error("private signing details") })
        val response = client.post("/openid4vci/challenge")
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertEquals(buildJsonObject {
            put("error", "server_error")
            put("error_description", "Client attestation challenge service is unavailable")
        }, response.body<JsonObject>())
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `module uses configured lifetime and supports migrated and explicit crypto2 token keys`() = runTest {
        for (type in listOf(KeyType.secp256r1, KeyType.Ed25519, KeyType.RSA)) {
            for (explicit in listOf(false, true)) {
                val key = JWKKey.generate(type)
                val stored = if (explicit) StoredKeyCodec.encodeToString(V1KeyMigration().migrate(
                    recordId = KeyId(key.getKeyId()), serialized = KeySerialization.serializeKeyToJson(key).jsonObject,
                    usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                )) else null
                val fixture = fixture(lifetime = 42, tokenKey = key, storedKey = stored)
                val challenge = fixture.challenges.issue(fixture.issuer)
                val claims = challenge.decodeJws().payload
                assertEquals(42, claims.getValue("exp").jsonPrimitive.long - claims.getValue("iat").jsonPrimitive.long)
                assertTrue(fixture.challenges.validate(challenge, fixture.issuer))
                assertFalse(fixture.challenges.validate(challenge, "https://other.example/openid4vci"))
                assertTrue(key.getPublicKey().verifyJws(challenge).isSuccess)
                assertEquals(CredentialNonceValidationResult.INVALID,
                    fixture.module.credentialNonceService.validate(challenge, fixture.nonceBinding))
            }
        }
    }

    @Test
    fun `non-JWK backend retains legacy challenge signing and authentication`() = testApplication {
        // A local backend alias exercises the legacy branch without a live KMS dependency.
        val backend = "issuer2-challenge-test-key"
        KeyManager.register<JWKKey>(backend) { JWKKey.generate(it.keyType) }
        try {
            val original = fixture()
            val serialized = Json.parseToJsonElement(original.config.ciTokenKey).jsonObject
            val legacy = Fixture(
                original.config.copy(ciTokenKey = JsonObject(serialized + ("type" to JsonPrimitive(backend))).toString()),
                original.tokenKey, original.material, original.instanceKey,
                proofReplayRepository = InMemoryProofReplayRepository(),
            )
            assertNull(legacy.module.crypto2TokenSigningKey)
            val challenge = legacy.challenges.issue(legacy.issuer)
            assertTrue(legacy.challenges.validate(challenge, legacy.issuer))
            val client = install(legacy)
            assertEquals(HttpStatusCode.Created, client.par(legacy, challenge).status)
        } finally {
            KeyManager.types.remove(backend)
            KeyManager.keyTypeGeneration.remove(backend)
        }
    }

    @Test
    fun `enabled challenges reject invalid crypto2 keys at startup without downgrade`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val otherKey = JWKKey.generate(KeyType.secp256r1)
        val mismatched = V1KeyMigration().migrate(
            recordId = KeyId(key.getKeyId()), serialized = KeySerialization.serializeKeyToJson(otherKey).jsonObject,
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
        val signingOnly = V1KeyMigration().migrate(
            recordId = KeyId(key.getKeyId()), serialized = KeySerialization.serializeKeyToJson(key).jsonObject,
            usages = setOf(KeyUsage.SIGN),
        )
        for (stored in listOf("invalid", StoredKeyCodec.encodeToString(mismatched),
            StoredKeyCodec.encodeToString(signingOnly))) {
            assertFails { fixture(tokenKey = key, storedKey = stored) }
        }
    }

    private suspend fun fixture(
        enabled: Boolean = true,
        anonymous: Boolean = false,
        lifetime: Long = 300,
        tokenKey: JWKKey? = null,
        storedKey: String? = null,
        requirePkce: Boolean = false,
        codeLifetimeSeconds: Long = AuthorizationCodeConfig.DEFAULT_LIFETIME_SECONDS,
        proofReplayRepository: ProofReplayRepository = InMemoryProofReplayRepository(),
    ): Fixture {
        val resolvedTokenKey = tokenKey ?: JWKKey.generate(KeyType.secp256r1)
        val material = createIssuer2ClientAttestationTestMaterial()
        val auth = if (enabled) material.withChallenges(lifetime) else material.clientAuthenticationConfig
        return Fixture(Issuer2ServiceConfig(
            baseUrl = "http://localhost",
            ciTokenKey = KeySerialization.serializeKey(resolvedTokenKey),
            ciTokenStoredKey = storedKey,
            requirePkce = requirePkce,
            authorizationCodeLifetimeSeconds = codeLifetimeSeconds,
            clientAuthenticationConfig = auth.copy(supportedMethods = auth.supportedMethods +
                    if (anonymous) listOf(ClientAuthenticationMethodConfig.PreAuthAnonymous) else emptyList()),
        ), resolvedTokenKey, material, generateIssuer2WalletInstanceKey(), proofReplayRepository)
    }

    private fun ApplicationTestBuilder.install(
        fixture: Fixture,
        surfaces: Set<Issuer2RouteSurface> = Issuer2RouteSurface.all,
        challengeService: AttestationChallengeService? = fixture.module.attestationChallengeService,
    ): HttpClient {
        if (ConfigManager.registeredConfigurations.none { it.id == "web" }) {
            ConfigManager.registerConfig("web", WebConfig::class)
        }
        ConfigManager.preloadConfig("web", WebConfig(corsAllowedOrigins = listOf("https://wallet.example")))
        ConfigManager.loadConfig(ConfigManager.ConfigData("web", WebConfig::class), emptyArray()).getOrThrow()
        application {
            configureMonitoring()
            configureHTTP()
            install(ContentNegotiation) { json(issuer2TestJson) }
            install(Authentication) { bearer("auth-oauth") {} }
            routing { fixture.controller(challengeService).register(this, surfaces) }
        }
        return apiClient()
    }

    private inner class Fixture(
        val config: Issuer2ServiceConfig,
        val tokenKey: JWKKey,
        val material: Issuer2ClientAttestationTestMaterial,
        val instanceKey: Key,
        proofReplayRepository: ProofReplayRepository,
    ) {
        val issuer = config.openId4VciBaseUrl()
        var codeConsumptions = 0
        private val codeStore = InMemoryAuthorizationCodeRepository()
        val codes = object : AuthorizationCodeRepository by codeStore {
            override suspend fun consume(pending: AuthorizationGrant, binding: AuthorizationGrantBinding?, retainUntil: Instant): Boolean {
                val spent = codeStore.consume(pending, binding, retainUntil)
                if (spent && binding != null) codeConsumptions++
                return spent
            }
        }
        val preAuthorizedCodes = InMemoryPreAuthorizedCodeRepository()
        val metadataConfig = Issuer2MetadataConfig(credentialConfigurations = mapOf("identity" to buildJsonObject {
            put("format", "dc+sd-jwt"); put("vct", "https://example.com/identity"); put("scope", "identity")
        }))
        private val typeMetadata = IssuerTypeMetadataCatalogue(
            config, metadataConfig, InMemoryPersistence("types", Duration.INFINITE),
        ).also(catalogues::add)
        val module = OpenId4VciModule.create(
            config, codes, preAuthorizedCodes, InMemoryPARRepository(), InMemoryRefreshTokenRepository(),
            metadataResolver = typeMetadata,
            proofReplayRepository = proofReplayRepository,
        )
        val challenges get() = assertNotNull(module.attestationChallengeService)

        val profiles = CredentialProfileService(Issuer2ProfilesConfig(), metadataConfig)
        val sessions = IssuanceSessionService(object : IssuanceSessionRepository {
            val records = mutableMapOf<String, IssuanceSession>()
            override suspend fun save(session: IssuanceSession) = session.also { records[it.sessionId] = it }
            override suspend fun get(sessionId: String) = records[sessionId]
            override suspend fun list() = records.values.toList()
            override suspend fun remove(sessionId: String) { records.remove(sessionId) }
            override suspend fun compareAndSet(expected: IssuanceSession, replacement: IssuanceSession): Boolean =
                records.replace(expected.sessionId, expected, replacement)
        })
        val metadata = MetadataService(config, metadataConfig, profiles, sessions, typeMetadata,
            preAuthorizedGrantAnonymousAccessSupported = module.preAuthorizedCodeIssuer.anonymousAccessSupported,
            pkceServiceConfig = module.pkceServiceConfig)
        val notifications = IssuanceNotificationService()
        val nonceBinding = CredentialNonceBinding(issuer, "$issuer/credential", "$issuer/nonce")

        fun protocol(service: AttestationChallengeService? = module.attestationChallengeService) = OpenId4VciProtocolService(
            module.oauth2Provider, sessions, profiles, metadata, notifications, module.credentialNonceService,
            attestationChallengeService = service,
        )

        fun controller(service: AttestationChallengeService?) = OpenId4VciController(
            metadata, protocol(service), CredentialOfferService(profiles, sessions, module.preAuthorizedCodeIssuer, config, notifications, typeMetadata), notifications,
        )

        suspend fun headers(challenge: String?) = material.attestationAssembler.buildAttestationHeaders(
            instanceKey, "wallet", issuer, challenge,
        )

        private fun issuanceSession(id: String, method: AuthenticationMethod, expiresAt: Instant, offer: CredentialOffer? = null) =
            IssuanceSession(
                sessionId = id, authenticationMethod = method,
                issuanceRequests = listOf(IssuanceRequest("credential", "profile", "identity", JsonObject(emptyMap()),
                    credentialData = JsonObject(emptyMap()))),
                expiresAt = expiresAt, credentialOffer = offer,
            )

        suspend fun authorizationCode(verifier: String? = null): String {
            val issuance = issuanceSession(UUID.randomUUID().toString(), AuthenticationMethod.AUTHORIZED, Clock.System.now() + 10.minutes)
            sessions.createSession(issuance)
            val session = DefaultSession(subject = issuance.sessionId, expiresAt = mapOf(TokenType.ACCESS_TOKEN to issuance.expiresAt))
            val request = assertIs<AuthorizationRequestResult.Success>(module.oauth2Provider.createAuthorizationRequest(
                mapOf("response_type" to listOf("code"), "client_id" to listOf("wallet"),
                    "redirect_uri" to listOf(REDIRECT), "scope" to listOf("identity")) +
                    (verifier?.let { mapOf("code_challenge" to listOf(Pkce.generateS256CodeChallenge(it)),
                        "code_challenge_method" to listOf("S256")) } ?: emptyMap())
            )).request
            return assertIs<AuthorizationResponseResult.Success>(module.oauth2Provider.createAuthorizationResponse(request, session)).response.code
        }

        suspend fun preAuthorizedCode(clientId: String?): String {
            val id = UUID.randomUUID().toString()
            val grant = module.preAuthorizedCodeIssuer.issue(PreAuthorizedCodeIssueRequest(
                clientId = clientId, scopes = setOf("identity"), session = DefaultSession(subject = id), issuanceSessionId = id,
            ))
            val offer = CredentialOffer.withPreAuthorizedCodeGrant(issuer, listOf("identity"), grant.code)
            sessions.createSession(issuanceSession(id, AuthenticationMethod.PRE_AUTHORIZED, grant.expiresAt, offer))
            return grant.code
        }

        suspend fun expiredChallenge() = JwtAttestationChallengeService(
            JwtSigningKeyResolver { tokenKey }, JwtVerificationKeyResolver { tokenKey },
            now = { Clock.System.now() - 10.minutes },
        ).issue(issuer)
    }

    private suspend fun HttpClient.par(
        fixture: Fixture,
        challenge: String?,
        parameters: Parameters = parParameters(),
    ): HttpResponse {
        val headers = fixture.headers(challenge)
        return submitForm("/openid4vci/par", parameters) {
            header(ClientAttestationHeaders.CLIENT_ATTESTATION, headers.attestationJwt)
            header(ClientAttestationHeaders.CLIENT_ATTESTATION_POP, headers.popJwt)
            header(HttpHeaders.Origin, "https://wallet.example")
        }
    }

    private suspend fun HttpClient.token(fixture: Fixture, parameters: Parameters, challenge: String?): HttpResponse {
        val headers = fixture.headers(challenge)
        return submitForm("/openid4vci/token", parameters) {
            header(ClientAttestationHeaders.CLIENT_ATTESTATION, headers.attestationJwt)
            header(ClientAttestationHeaders.CLIENT_ATTESTATION_POP, headers.popJwt)
            header(HttpHeaders.Origin, "https://wallet.example")
        }
    }

    private suspend fun HttpResponse.assertChallengeError(fixture: Fixture): String {
        assertEquals(HttpStatusCode.BadRequest, status, bodyAsText())
        assertEquals("use_attestation_challenge", body<JsonObject>().string("error"))
        assertEquals("no-store", headers[HttpHeaders.CacheControl])
        assertTrue(headers[HttpHeaders.AccessControlExposeHeaders].orEmpty()
            .contains(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE, ignoreCase = true))
        return assertNotNull(headers[ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE]).also {
            assertTrue(fixture.challenges.validate(it, fixture.issuer))
        }
    }

    private suspend fun HttpResponse.assertToken(): JsonObject {
        assertEquals(HttpStatusCode.OK, status, bodyAsText())
        assertNull(headers[ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE])
        return body<JsonObject>().also { assertTrue(it.string("access_token").isNotBlank()) }
    }

    private fun challengeService(issue: suspend () -> String) = object : AttestationChallengeService {
        override suspend fun issue(authorizationServerIssuer: String) = issue()
        override suspend fun validate(challenge: String, authorizationServerIssuer: String) = false
    }

    private fun Issuer2ClientAttestationTestMaterial.withChallenges(lifetime: Long = 300) =
        clientAuthenticationConfig.copy(supportedMethods = listOf(
            assertNotNull(clientAuthenticationConfig.clientAttestationMethod()).copy(challenge = AttestationChallengeConfig(lifetime)),
        ))

    private fun parParameters() = Parameters.build {
        append("client_id", "wallet"); append("response_type", "code")
        append("redirect_uri", REDIRECT); append("scope", "identity")
    }

    companion object {
        private const val REDIRECT = "https://wallet.example/callback"
        private fun JsonObject.string(name: String) = getValue(name).jsonPrimitive.content
    }
}
