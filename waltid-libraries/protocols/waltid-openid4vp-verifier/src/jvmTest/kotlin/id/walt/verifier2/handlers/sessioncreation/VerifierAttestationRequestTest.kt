package id.walt.verifier2.handlers.sessioncreation

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.jose.CompactJws
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.NoMeta
import id.walt.did.dids.DidService
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.ClientValidationResult
import id.walt.openid4vp.clientidprefix.RequestContext
import id.walt.openid4vp.clientidprefix.prefixes.VerifierAttestation
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.authrequest.Verifier2RequestUriPostHandler
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Clock

class VerifierAttestationRequestTest {
    private lateinit var verifierKey: JWKKey
    private lateinit var attesterKey: JWKKey
    private lateinit var attesterDid: String
    private val clientId = "verifier_attestation:verifier.example"

    @BeforeTest
    fun initialize() = runTest {
        DidService.minimalInit()
        verifierKey = JWKKey.generate(KeyType.Ed25519)
        attesterKey = JWKKey.generate(KeyType.Ed25519)
        attesterDid = DidService.registerByKey("key", attesterKey).did
    }

    private suspend fun attestation(subject: String = "verifier.example", expiresIn: Long = 300, key: JWKKey = verifierKey): String =
        attesterKey.signJws(
            buildJsonObject {
                put("iss", attesterDid)
                put("sub", subject)
                put("exp", Clock.System.now().epochSeconds + expiresIn)
                put("cnf", buildJsonObject { put("jwk", key.getPublicKey().exportJWKObject()) })
            }.toString().encodeToByteArray(),
            mapOf(
                "typ" to JsonPrimitive("verifier-attestation+jwt"),
                "kid" to JsonPrimitive(DidService.resolveAuthenticationMethodId(attesterDid, attesterKey.getKeyId())),
            ),
        )

    private suspend fun session(token: String?, identifier: String = clientId, signed: Boolean = true): Verification2Session =
        VerificationSessionCreator.createVerificationSession(
            setup = CrossDeviceFlowSetup(core = GeneralFlowConfig(
                signedRequest = signed,
                clientId = identifier,
                key = DirectSerializedKey(verifierKey),
                verifierAttestation = token,
                dcqlQuery = DcqlQuery(listOf(CredentialQuery("pid", CredentialFormat.DC_SD_JWT, meta = NoMeta))),
            )),
            clientId = identifier,
            urlPrefix = "https://verifier.example/verification-session",
            urlHost = "openid4vp://authorize",
            key = verifierKey,
        )

    private suspend fun authenticate(session: Verification2Session, trusted: Boolean = true): ClientValidationResult =
        VerifierAttestation("verifier.example", clientId).authenticateVerifierAttestation(
            VerifierAttestation("verifier.example", clientId),
            RequestContext(
                clientId = clientId,
                clientMetadata = ClientMetadata(),
                requestObjectJws = assertNotNull(session.signedAuthorizationRequestJwt),
                responseUri = session.authorizationRequest?.responseUri,
            ),
            ClientIdTrustConfiguration(trustedVerifierAttestationIssuers = if (trusted) setOf(attesterDid) else emptySet()),
        )

    @Test
    fun `generated request authenticates to the wallet and survives session serialization`() = runTest {
        val token = attestation()
        val original = session(token)
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(original))
        assertEquals(token, restored.setup.core.verifierAttestation)
        assertEquals(token, CompactJws.decodeUnverified(assertNotNull(restored.signedAuthorizationRequestJwt))
            .protectedHeader["jwt"]?.jsonPrimitive?.content)
        assertIs<ClientValidationResult.Success>(authenticate(restored))
        assertIs<ClientValidationResult.Failure>(authenticate(restored, trusted = false))
    }

    @Test
    fun `wallet rejects expired mismatched subject and mismatched proof key attestations`() = runTest {
        for (token in listOf(attestation(expiresIn = -60), attestation(subject = "another.example"),
            attestation(key = JWKKey.generate(KeyType.Ed25519)))) {
            assertIs<ClientValidationResult.Failure>(authenticate(session(token)))
        }
    }

    @Test
    fun `creator rejects missing malformed unsigned and wrong-prefix attestation configuration`() = runTest {
        assertFailsWith<IllegalArgumentException> { session(null) }
        assertFailsWith<IllegalArgumentException> { session("invalid") }
        assertFailsWith<IllegalArgumentException> { session(attestation(), signed = false) }
        assertFailsWith<IllegalArgumentException> { session(attestation(), "x509_san_dns:verifier.example") }
    }

    @Test
    fun `request URI POST preserves attestation when binding the wallet nonce after restart`() = runTest {
        val token = attestation()
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(session(token)))
        testApplication {
            application {
                routing {
                    post("/request") {
                        Verifier2RequestUriPostHandler.run {
                            call.respondRequestUriPost(restored, updateSessionCallback = { current, _, block -> current.apply(block) })
                        }
                    }
                }
            }
            val response = client.post("/request") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("wallet_nonce=wallet-nonce")
            }
            assertEquals(200, response.status.value)
            val signed = response.bodyAsText()
            assertEquals(token, CompactJws.decodeUnverified(signed).protectedHeader["jwt"]?.jsonPrimitive?.content)
            assertIs<ClientValidationResult.Success>(authenticate(restored.copy(signedAuthorizationRequestJwt = signed)))
        }
    }
}
