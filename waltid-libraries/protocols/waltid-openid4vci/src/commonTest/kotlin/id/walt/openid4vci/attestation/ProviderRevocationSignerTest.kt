package id.walt.openid4vci.attestation

import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.exportPublicJwkObject
import id.walt.crypto2.keys.Key
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.clientauth.ClientAuthenticationContext
import id.walt.openid4vci.clientauth.ClientAuthenticationEndpoint
import id.walt.openid4vci.clientauth.ClientAuthenticationResult
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerificationMethod
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifierConfig
import id.walt.openid4vci.clientauth.attestation.verifier.toClientAttestationConfig
import id.walt.openid4vci.errors.CredentialProtocolException
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.proofs.CredentialProofValidationContext
import id.walt.openid4vci.proofs.CredentialProofValidationException
import id.walt.openid4vci.proofs.attestation.KeyAttestationConfig
import id.walt.openid4vci.proofs.attestation.KeyAttestationVerificationMethod
import id.walt.openid4vci.proofs.attestation.KeyAttestationVerifier
import id.walt.openid4vci.proofs.attestation.VerifiedKeyAttestation
import id.walt.openid4vci.proofs.attestation.toVerificationOptions
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.trust.decision.TrustSubject
import id.walt.trust.model.AuthenticityState
import id.walt.trust.model.FreshnessState
import id.walt.trust.model.SourceFamily
import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.model.TrustEvidence
import id.walt.trust.model.TrustSource
import id.walt.trust.model.TrustStatus
import id.walt.trust.model.TrustedEntity
import id.walt.trust.model.TrustedEntityType
import id.walt.trust.model.TrustedService
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/** ETSI TS 119 602 Annex E lets a wallet provider sign status lists with its revocation service's certificate. */
class ProviderRevocationSignerTest {
    private val now = Clock.System.now()
    private val uri = "https://wallet-provider.example/status/1"
    private val issuer = "https://issuer.example"
    private val accepting = AttestationStatusPolicy(requireStatusReference = true, acceptProviderRevocationSigner = true)

    @Test
    fun `the provider's own revocation signer decides the status`() = runTest {
        val registry = registry()
        for ((state, outcome) in listOf(
            0 to AttestationStatusOutcome.VALID, 1 to AttestationStatusOutcome.INVALID, 2 to AttestationStatusOutcome.SUSPENDED,
        )) {
            assertEquals(outcome, registry.validate(statusList(registry.revocation, state)))
        }
        val request = registry.evaluator.requests.last()
        assertEquals(TrustEvidence.WALLET_REVOCATION, request.expectedServiceType)
        assertEquals(setOf(TrustedEntityType.WALLET_PROVIDER), request.expectedEntityTypes)
        assertEquals(now, request.at)
    }

    @Test
    fun `without the setting only the attester key is accepted and the registry is not asked`() = runTest {
        val registry = registry()
        val policy = AttestationStatusPolicy(requireStatusReference = true)
        for (state in listOf(0, 1)) {
            assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(registry.revocation, state), policy))
        }
        assertEquals(AttestationStatusOutcome.VALID, registry.validate(statusList(registry.issuance, 0), policy))
        assertEquals(AttestationStatusOutcome.INVALID, registry.validate(statusList(registry.issuance, 1), policy))
        assertTrue(registry.evaluator.requests.isEmpty())
        assertNull(registry.evidence(policy).attesterTrust)
        assertFalse("attesterTrust" in Json.encodeToString(registry.evidence(policy)))
        assertFalse("acceptProviderRevocationSigner" in Json.encodeToString(registry.evidence(policy)))
    }

    @Test
    fun `even the attester key needs a listed revocation role when enabled`() = runTest {
        val registry = registry()
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(registry.issuance, 0)))
        val dualRole = registry(change = { it.copy(matchedService = it.matchedService!!.copy(serviceType = TrustEvidence.WALLET_REVOCATION)) })
        assertEquals(AttestationStatusOutcome.INVALID, dualRole.validate(statusList(dualRole.issuance, 1)))
    }

    @Test
    fun `another provider's revocation signer can neither revoke nor approve`() = runTest {
        val registry = registry()
        for (state in listOf(0, 1)) {
            assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(registry.otherRevocation, state)))
        }
        // The same registered provider in another trust list is not the entry that admitted the attester.
        val otherList = registry { it.copy(sourceId = "other-list") }
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, otherList.validate(statusList(otherList.revocation, 0)))
    }

    @Test
    fun `an untrusted signer or a signer of another role is refused`() = runTest {
        val registry = registry()
        val unlisted = TestAttesterPki.create()
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(unlisted, 0)))
        // Even a resolver that ignores the requested service type cannot turn an issuance certificate into a status signer.
        val wrongRole = registry { it.copy(service = ISSUANCE) }
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, wrongRole.validate(statusList(wrongRole.revocation, 0)))
    }

    @Test
    fun `the listed certificate must have signed the list and be presented`() = runTest {
        val registry = registry()
        val forged = statusList(registry.revocation, 0, signer = generateTestP256Key("attacker"))
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(forged))
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(registry.revocation, 0, x5c = null)))
        val reversed = JsonArray(registry.revocation.x5c.reversed())
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(registry.revocation, 0, x5c = reversed)))
        assertTrue(registry.evaluator.requests.isEmpty(), "A forged list must not reach the registry")
    }

    @Test
    fun `stale unauthenticated unavailable and entry-less decisions are refused`() = runTest {
        val refused = listOf<(TrustDecision) -> TrustDecision>(
            { it.copy(sourceFreshness = FreshnessState.STALE) },
            { it.copy(sourceAssurance = it.sourceAssurance.copy(accepted = false)) },
            // The list that admitted the attester was authenticated, so a weaker one cannot name its status signer.
            { it.copy(sourceAssurance = it.sourceAssurance.copy(authenticityState = AuthenticityState.INTEGRITY_VERIFIED)) },
            { it.copy(evidence = emptyList()) },
            { it.copy(evidence = listOf(it.evidence.single().copy(value = "rotated-entry"))) },
            { it.copy(evidence = listOf(it.evidence.single().copy(metadata = emptyMap()))) },
            { it.copy(evidence = listOf(it.evidence.single().copy(metadata = mapOf(TrustEvidence.WALLET_SOLUTION to "wallet-b")))) },
            { it.copy(matchedService = null) },
            { it.copy(matchedService = it.matchedService!!.copy(entityId = "someone-else")) },
            { unavailableDecision },
        )
        refused.forEachIndexed { index, change ->
            val registry = registry(change = change)
            assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validate(statusList(registry.revocation, 0)), "case $index")
        }
        val registry = registry()
        val list = statusList(registry.revocation, 0)
        val evidence = registry.evidence(accepting)
        val withoutEvaluator = AttestationStatusValidator(AttestationStatusResolver { list }, { now })
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, withoutEvaluator.validate(listOf(evidence)).outcome)
        // The registry did not say that the attester's entity ID identifies one provider.
        val missingSolution = evidence.copy(attesterTrust = evidence.attesterTrust!!.copy(walletSolution = null))
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validator(list).validate(listOf(missingSolution)).outcome)
        val ambiguous = evidence.copy(attesterTrust = evidence.attesterTrust!!.copy(providerEntry = null))
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, registry.validator(list).validate(listOf(ambiguous)).outcome)
    }

    @Test
    fun `one checkpoint asks the registry once and still compares every provider`() = runTest {
        val registry = registry()
        val own = registry.evidence(accepting)
        val other = own.copy(attesterTrust = own.attesterTrust!!.copy(entityId = "provider-b"))
        val validator = registry.validator(statusList(registry.revocation, 0))
        assertEquals(AttestationStatusOutcome.VALID, validator.validate(listOf(own, own)).outcome)
        assertEquals(1, registry.evaluator.requests.size)
        assertEquals(AttestationStatusOutcome.UNVERIFIABLE, validator.validate(listOf(own, other)).outcome)
        assertEquals(2, registry.evaluator.requests.size)
    }

    @Test
    fun `captured evidence keeps the provider across serialization`() = runTest {
        val registry = registry()
        val restored = Json.decodeFromString<VerifiedAttestationStatus>(Json.encodeToString(registry.evidence(accepting)))
        val outcome = registry.validator(statusList(registry.revocation, 1)).validate(listOf(restored)).outcome
        assertEquals(AttestationStatusOutcome.INVALID, outcome)
    }

    @Test
    fun `key attestations use the configured registry for their status signer`() = runTest {
        val registry = registry()
        val verified = verifyKeyAttestation(registry, statusList(registry.revocation, 0))
        assertEquals(ISSUANCE, registry.evaluator.requests.first().expectedServiceType)
        assertEquals("provider-a", verified.status?.attesterTrust?.entityId)
        val revoked = assertFailsWith<CredentialProtocolException> {
            verifyKeyAttestation(registry, statusList(registry.revocation, 1))
        }
        assertEquals("Accepted attestation has been revoked", revoked.error.description)
        val other = assertFailsWith<CredentialProtocolException> {
            verifyKeyAttestation(registry, statusList(registry.otherRevocation, 0))
        }
        assertEquals("Attestation status could not be verified", other.error.description)
        assertFailsWith<CredentialProtocolException> {
            verifyKeyAttestation(registry, statusList(registry.revocation, 0), AttestationStatusPolicy())
        }
    }

    @Test
    fun `client attestations use the configured registry for their status signer`() = runTest {
        val registry = registry()
        val accepted = assertIs<ClientAuthenticationResult.Authenticated>(authenticate(registry, statusList(registry.revocation, 0)))
        assertEquals(ISSUANCE, registry.evaluator.requests.first().expectedServiceType)
        assertEquals("provider-a", accepted.client.attestation?.status?.attesterTrust?.entityId)
        val revoked = assertIs<ClientAuthenticationResult.Failure>(authenticate(registry, statusList(registry.revocation, 1)))
        assertEquals("invalid_client", revoked.error.error)
        val other = assertIs<ClientAuthenticationResult.Failure>(authenticate(registry, statusList(registry.otherRevocation, 0)))
        assertEquals("temporarily_unavailable", other.error.error)
        val disabled = authenticate(registry, statusList(registry.revocation, 0), AttestationStatusPolicy())
        assertEquals("temporarily_unavailable", assertIs<ClientAuthenticationResult.Failure>(disabled).error.error)
    }

    @Test
    fun `a revocation service cannot issue WIA or KA even if the registry ignores the role filter`() = runTest {
        val registry = registry()
        registry.issuanceDecision = { it.copy(matchedService = it.matchedService!!.copy(serviceType = TrustEvidence.WALLET_REVOCATION)) }
        for (policy in listOf(accepting, AttestationStatusPolicy())) {
            val list = statusList(registry.issuance, 0)
            val refused = assertIs<ClientAuthenticationResult.Failure>(authenticate(registry, list, policy))
            assertEquals("invalid_client", refused.error.error)
            val denied = assertFailsWith<CredentialProofValidationException> { verifyKeyAttestation(registry, list, policy) }
            assertEquals("invalid_proof", denied.errorCode)
        }
    }

    @Test
    fun `verification methods that do not identify the provider reject the setting`() = runTest {
        val jwk = generateTestP256Key("static").exportPublicJwkObject()
        for (method in listOf(
            KeyAttestationVerificationMethod.X509TrustRegistry(setOf(TrustedEntityType.PID_PROVIDER)),
            KeyAttestationVerificationMethod.StaticJwk(jwk), KeyAttestationVerificationMethod.KeyReference("key"),
            KeyAttestationVerificationMethod.X509Chain(listOf("root")),
        )) assertFailsWith<IllegalArgumentException> { KeyAttestationConfig(method, statusPolicy = accepting) }
        for (method in listOf(
            ClientAttestationVerificationMethod.X509TrustRegistry(setOf(TrustedEntityType.PID_PROVIDER)),
            ClientAttestationVerificationMethod.StaticJwk(jwk), ClientAttestationVerificationMethod.KeyReference("key"),
            ClientAttestationVerificationMethod.X509Chain(listOf("root")),
        )) assertFailsWith<IllegalArgumentException> { ClientAttestationVerifierConfig(method, accepting) }
    }

    private data class Listing(val entityId: String, val service: String, val sourceId: String = LIST)

    /** A registry holding provider A's issuance and revocation services and provider B's revocation service. */
    private inner class Registry(
        val issuance: TestAttesterPki,
        val revocation: TestAttesterPki,
        val otherRevocation: TestAttesterPki,
        private val issuanceJwk: JsonObject,
        revocationListing: Listing,
        change: (TrustDecision) -> TrustDecision,
    ) {
        private val listings = mapOf(
            issuance.chainBase64 to Listing("provider-a", ISSUANCE),
            revocation.chainBase64 to revocationListing,
            otherRevocation.chainBase64 to Listing("provider-b", TrustEvidence.WALLET_REVOCATION),
        )
        var issuanceDecision: (TrustDecision) -> TrustDecision = { it }
        val evaluator = RecordingTrustEvaluator { request ->
            val listing = listings[(request.subject as TrustSubject.CertificateChain).pemOrDer]
            when {
                listing == null -> TrustDecision(TrustDecisionCode.NOT_TRUSTED)
                request.expectedServiceType == TrustEvidence.WALLET_REVOCATION -> change(decision(listing))
                else -> issuanceDecision(decision(listing))
            }
        }

        fun evidence(policy: AttestationStatusPolicy): VerifiedAttestationStatus = captureAttestationStatus(
            buildJsonObject { putStatus() }, issuanceJwk, policy, now, AttestationStatusClaim.CLIENT_ATTESTATION,
            trust = AttestationTrustMatch.from(decision(listings.getValue(issuance.chainBase64))),
        )

        fun validator(list: String) = AttestationStatusValidator(AttestationStatusResolver { list }, { now }, evaluator)

        suspend fun validate(list: String, policy: AttestationStatusPolicy = accepting) =
            validator(list).validate(listOf(evidence(policy))).outcome
    }

    private suspend fun registry(
        change: (TrustDecision) -> TrustDecision = { it },
        listing: (Listing) -> Listing = { it },
    ): Registry {
        val issuance = TestAttesterPki.create()
        return Registry(
            issuance, TestAttesterPki.create(), TestAttesterPki.create(), issuance.leafKey.exportPublicJwkObject(),
            listing(Listing("provider-a", TrustEvidence.WALLET_REVOCATION)), change,
        )
    }

    private fun decision(listing: Listing) = registryDecision().copy(
        matchedSource = TrustSource(listing.sourceId, SourceFamily.LOTE, "Wallet providers"),
        matchedEntity = TrustedEntity(listing.entityId, listing.sourceId, TrustedEntityType.WALLET_PROVIDER, listing.entityId),
        matchedService = TrustedService("service", listing.sourceId, listing.entityId, listing.service, TrustStatus.GRANTED),
        evidence = listOf(TrustEvidence(
            TrustEvidence.WALLET_PROVIDER_ENTRY, "entry-of-${listing.entityId}",
            mapOf(TrustEvidence.WALLET_SOLUTION to "wallet-a"),
        )),
    )

    private fun JsonObjectBuilder.putStatus() = putJsonObject("status") {
        putJsonObject("status_list") { put("idx", 0); put("uri", uri) }
    }

    private suspend fun statusList(
        pki: TestAttesterPki,
        state: Int,
        signer: Key = pki.leafKey,
        x5c: JsonArray? = pki.x5c,
    ): String = CompactJws.sign(
        payload = buildJsonObject {
            put("sub", uri); put("iat", now.epochSeconds); put("exp", now.epochSeconds + 3600)
            putJsonObject("status_list") {
                put("bits", 8); put("lst", TokenStatusListCodec.encode(byteArrayOf(state.toByte())))
            }
        }.toString().encodeToByteArray(),
        key = signer,
        algorithm = JwsAlgorithm.ES256,
        protectedHeader = buildJsonObject { put("typ", "statuslist+jwt"); x5c?.let { put("x5c", it) } },
    )

    private suspend fun verifyKeyAttestation(
        registry: Registry,
        list: String,
        policy: AttestationStatusPolicy = accepting,
    ): VerifiedKeyAttestation {
        val holderJwk = generateTestP256Key("holder").exportPublicJwkObject()
        val attestation = CompactJws.sign(
            payload = buildJsonObject {
                put("iat", now.epochSeconds); put("exp", now.epochSeconds + 600)
                putJsonObject("key_storage_status") { putStatus() }
                put("attested_keys", JsonArray(listOf(holderJwk)))
            }.toString().encodeToByteArray(),
            key = registry.issuance.leafKey,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject { put("typ", "key-attestation+jwt"); put("x5c", registry.issuance.x5c) },
        )
        val method = KeyAttestationVerificationMethod.X509TrustRegistry(setOf(TrustedEntityType.WALLET_PROVIDER))
        return KeyAttestationVerifier(now = { now }).verify(
            attestation, null, CredentialProofValidationContext(issuer),
            CredentialConfiguration(CredentialFormat.SD_JWT_VC, vct = "identity"),
            KeyAttestationConfig(method, statusPolicy = policy).toVerificationOptions(
                statusResolver = AttestationStatusResolver { list }, trustEvaluator = registry.evaluator,
            ),
        )
    }

    private suspend fun authenticate(
        registry: Registry,
        list: String,
        policy: AttestationStatusPolicy = accepting,
    ): ClientAuthenticationResult {
        val holder = generateTestP256Key("holder")
        val holderJwk = holder.exportPublicJwkObject()
        val wia = CompactJws.sign(
            payload = buildJsonObject {
                put("sub", "wallet"); put("iat", now.epochSeconds); put("exp", now.epochSeconds + 600)
                putJsonObject("client_status") { putStatus() }
                putJsonObject("cnf") { put("jwk", holderJwk) }
            }.toString().encodeToByteArray(),
            key = registry.issuance.leafKey,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject { put("typ", "oauth-client-attestation+jwt"); put("x5c", registry.issuance.x5c) },
        )
        val pop = CompactJws.sign(
            payload = buildJsonObject {
                put("iss", "wallet"); put("aud", issuer); put("iat", now.epochSeconds); put("jti", "pop")
            }.toString().encodeToByteArray(),
            key = holder,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject { put("typ", "oauth-client-attestation-pop+jwt") },
        )
        val method = ClientAttestationVerificationMethod.X509TrustRegistry(setOf(TrustedEntityType.WALLET_PROVIDER))
        return ClientAttestationVerifierConfig(method, policy).toClientAttestationConfig(
            proofReplayRepository = InMemoryProofReplayRepository(),
            statusResolver = AttestationStatusResolver { list },
            trustEvaluator = registry.evaluator,
        ).toAuthenticationMethod().authenticate(
            ClientAuthenticationEndpoint.TOKEN, emptyMap(),
            mapOf(
                ClientAttestationHeaders.CLIENT_ATTESTATION to listOf(wia),
                ClientAttestationHeaders.CLIENT_ATTESTATION_POP to listOf(pop),
            ),
            ClientAuthenticationContext(authorizationServerIssuer = issuer),
        )
    }

    private companion object {
        const val LIST = "wallet-provider-list"
        const val ISSUANCE = "http://uri.etsi.org/19602/SvcType/WalletSolution/Issuance"
    }
}
