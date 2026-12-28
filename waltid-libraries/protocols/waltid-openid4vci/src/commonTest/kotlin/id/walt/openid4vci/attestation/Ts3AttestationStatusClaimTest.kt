package id.walt.openid4vci.attestation

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.*
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.errors.ClientRequestException
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.attestation.AttestationStatusClaim.CLIENT_ATTESTATION
import id.walt.openid4vci.attestation.AttestationStatusClaim.KEY_ATTESTATION
import id.walt.openid4vci.clientauth.*
import id.walt.openid4vci.clientauth.attestation.*
import id.walt.openid4vci.clientauth.attestation.verifier.Crypto2KeyBasedClientAttestationVerifier
import id.walt.openid4vci.errors.CredentialProtocolException
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.proofs.CredentialProofValidationContext
import id.walt.openid4vci.proofs.attestation.KeyAttestationTrustResolver
import id.walt.openid4vci.proofs.attestation.KeyAttestationVerificationOptions
import id.walt.openid4vci.proofs.attestation.KeyAttestationVerifier
import id.walt.openid4vci.proofs.attestation.VerifiedKeyAttestation
import id.walt.statuslist.codec.TokenStatusListCodec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

/** EUDI TS3 (v1.5) puts the WIA reference in `client_status.status` and the KA reference in `key_storage_status.status`. */
class Ts3AttestationStatusClaimTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val now = Instant.fromEpochSeconds(1_800_000_000)
    private val uri = "https://wallet-provider.example/status/1"
    private val issuer = "https://issuer.example"

    private suspend fun key(id: String) = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
        KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
    ))

    private fun reference(index: Int, listUri: String = uri) = buildJsonObject {
        putJsonObject("status_list") { put("idx", index); put("uri", listUri) }
    }

    private fun wrapper(index: Int, listUri: String = uri) = buildJsonObject {
        put("status", reference(index, listUri)); put("exp", now.epochSeconds + 31 * 86_400)
    }

    private fun capture(payload: JsonObject, claim: AttestationStatusClaim, required: Boolean = false) =
        captureAttestationStatus(payload, null, AttestationStatusPolicy(required), now, claim)

    private suspend fun listJwt(signer: Key, state: Byte) = CompactJws.sign(buildJsonObject {
        put("sub", uri); put("iat", now.epochSeconds); put("exp", now.epochSeconds + 3600)
        putJsonObject("status_list") { put("bits", 8); put("lst", TokenStatusListCodec.encode(byteArrayOf(state))) }
    }.toString().encodeToByteArray(), signer, JwsAlgorithm.ES256, buildJsonObject { put("typ", "statuslist+jwt") })

    @Test fun eachAttestationReadsItsOwnTs3Wrapper() {
        for (claim in AttestationStatusClaim.entries) {
            val captured = capture(buildJsonObject { put(claim.wrapper, wrapper(5)) }, claim, required = true)
            assertEquals(AttestationStatusReference(uri, 5), captured.reference, claim.name)
        }
    }

    @Test fun theOtherAttestationsWrapperIsNoStatusReference() {
        val wia = buildJsonObject { put(KEY_ATTESTATION.wrapper, wrapper(5)) }
        assertNull(capture(wia, CLIENT_ATTESTATION).reference)
        assertFailsWith<ClientRequestException> { capture(wia, CLIENT_ATTESTATION, required = true) }
        val ka = buildJsonObject { put(CLIENT_ATTESTATION.wrapper, wrapper(5)) }
        assertNull(capture(ka, KEY_ATTESTATION).reference)
        assertFailsWith<ClientRequestException> { capture(ka, KEY_ATTESTATION, required = true) }
    }

    @Test fun statusAndWrapperMayNameTheSameEntry() {
        for (claim in AttestationStatusClaim.entries) {
            val payload = buildJsonObject { put("status", reference(7)); put(claim.wrapper, wrapper(7)) }
            assertEquals(AttestationStatusReference(uri, 7), capture(payload, claim).reference, claim.name)
        }
    }

    @Test fun statusAndWrapperNamingDifferentEntriesAreRejected() {
        for (claim in AttestationStatusClaim.entries) {
            for (other in listOf(wrapper(8), wrapper(7, "https://wallet-provider.example/status/2"))) {
                val payload = buildJsonObject { put("status", reference(7)); put(claim.wrapper, other) }
                assertFailsWith<ClientRequestException>("${claim.name}: $other") { capture(payload, claim) }
            }
        }
    }

    @Test fun malformedWrappersAreRejected() {
        val malformed = listOf(
            JsonNull, JsonPrimitive("revoked"), JsonArray(listOf(reference(1))), JsonObject(emptyMap()),
            buildJsonObject { put("exp", now.epochSeconds) },
            buildJsonObject { put("status", JsonPrimitive("revoked")) },
            buildJsonObject { put("status", reference(-1)) },
            buildJsonObject { put("status", reference(1, "statuslists/1")) },
        )
        for (claim in AttestationStatusClaim.entries) {
            for (value in malformed) {
                val malformedWrapper = buildJsonObject { put(claim.wrapper, value) }
                assertFailsWith<ClientRequestException> { capture(malformedWrapper, claim) }
                assertFailsWith<ClientRequestException> {
                    capture(buildJsonObject { put("status", reference(1)); put(claim.wrapper, value) }, claim)
                }
            }
        }
    }

    @Test fun aRevokedWiaWithOnlyClientStatusIsRefusedAtTheTokenEndpoint() = runTest {
        val failure = assertIs<ClientAuthenticationResult.Failure>(authenticate(key("wallet-provider"), state = 1))
        assertEquals("invalid_client", failure.error.error)
        assertEquals("Accepted attestation has been revoked", failure.error.description)
    }

    @Test fun aValidWiaWithOnlyClientStatusKeepsItsReferenceAndSigner() = runTest {
        val signer = key("wallet-provider")
        val result = assertIs<ClientAuthenticationResult.Authenticated>(authenticate(signer, state = 0))
        val status = assertNotNull(result.client.attestation?.status)
        assertEquals(AttestationStatusReference(uri, 0), status.reference)
        assertEquals(signer.exportPublicJwkObject(), status.attesterPublicJwk)
    }

    @Test fun aRevokedKaWithOnlyKeyStorageStatusIsDenied() = runTest {
        val failure = assertFailsWith<CredentialProtocolException> { verifyKeyAttestation(key("wallet-provider"), state = 1) }
        assertEquals("credential_request_denied", failure.error.error)
        assertEquals("Accepted attestation has been revoked", failure.error.description)
    }

    @Test fun aValidKaWithOnlyKeyStorageStatusKeepsItsReference() = runTest {
        val verified = verifyKeyAttestation(key("wallet-provider"), state = 0)
        assertEquals(AttestationStatusReference(uri, 0), verified.status?.reference)
    }

    private suspend fun authenticate(signer: Key, state: Byte): ClientAuthenticationResult {
        val holder = key("holder")
        val holderJwk = holder.exportPublicJwkObject()
        val wia = CompactJws.sign(buildJsonObject {
            put("sub", "wallet"); put("iat", now.epochSeconds); put("exp", now.epochSeconds + 3600)
            putJsonObject("cnf") { put("jwk", holderJwk) }
            put(CLIENT_ATTESTATION.wrapper, wrapper(0))
        }.toString().encodeToByteArray(), signer, JwsAlgorithm.ES256, buildJsonObject { put("typ", "oauth-client-attestation+jwt") })
        val pop = CompactJws.sign(buildJsonObject {
            put("aud", issuer); put("iat", now.epochSeconds); put("jti", "pop")
        }.toString().encodeToByteArray(), holder, JwsAlgorithm.ES256, buildJsonObject { put("typ", "oauth-client-attestation-pop+jwt") })
        val statusList = listJwt(signer, state)
        var fetches = 0
        val method = AttestationBasedClientAuthenticationMethod(
            Crypto2KeyBasedClientAttestationVerifier { _, _ -> listOf(signer) },
            proofReplayRepository = InMemoryProofReplayRepository(), clock = { now },
            statusResolver = AttestationStatusResolver { fetches++; statusList },
        )
        val result = method.authenticate(ClientAuthenticationEndpoint.TOKEN, emptyMap(), mapOf(
            ClientAttestationHeaders.CLIENT_ATTESTATION to listOf(wia), ClientAttestationHeaders.CLIENT_ATTESTATION_POP to listOf(pop),
        ), ClientAuthenticationContext(authorizationServerIssuer = issuer))
        assertEquals(1, fetches)
        return result
    }

    private suspend fun verifyKeyAttestation(signer: Key, state: Byte): VerifiedKeyAttestation {
        val holderJwk = key("holder").exportPublicJwkObject()
        val attestation = CompactJws.sign(buildJsonObject {
            put("iat", now.epochSeconds); put("exp", now.epochSeconds + 3600)
            put("attested_keys", JsonArray(listOf(holderJwk)))
            put(KEY_ATTESTATION.wrapper, wrapper(0))
        }.toString().encodeToByteArray(), signer, JwsAlgorithm.ES256, buildJsonObject { put("typ", "key-attestation+jwt") })
        val statusList = listJwt(signer, state)
        return KeyAttestationVerifier(now = { now }).verify(
            attestation, proofType = null, context = CredentialProofValidationContext(issuer),
            configuration = CredentialConfiguration(CredentialFormat.SD_JWT_VC, vct = "identity"),
            options = KeyAttestationVerificationOptions(
                KeyAttestationTrustResolver { _, _, _ -> listOf(signer) },
                statusPolicy = AttestationStatusPolicy(requireStatusReference = true),
                statusResolver = AttestationStatusResolver { statusList },
            ),
        )
    }
}
