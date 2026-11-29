package id.walt.wallet2.mobile

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.wallet2.consent.PaymentConsentException
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialPreview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialResponse
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.persistence.keys.*
import io.ktor.http.URLBuilder
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Fake native facts exercise the adapter and mobile pipeline, not physical authentication. */
class NativeScaPresentationAuthorizerTest {
    // Metadata requests use a real dispatcher; virtual time must not expire their timeout.
    private fun test(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

    @Test
    fun biometricOnlyKeyUsesTheReviewedDcApiPathAndSignedProof() = test {
        for (evidence in listOf(KeyAuthorizationEvidence.NATIVE_ATTRIBUTES, KeyAuthorizationEvidence.CREATION_RECORD)) {
            val fixture = fixture()
            fixture.provider.facts = fixture.provider.facts.copy(authorizationEvidence = evidence)
            val preview = fixture.preview()
            val response = fixture.submit(preview)
            val vp = Json.parseToJsonElement(response.dataJson).jsonObject.getValue("vp_token")
                .jsonObject.getValue("payment").jsonArray.single().jsonPrimitive.content
            val verified = CompactJws.verify(vp.substringAfterLast('~'), fixture.key, JwsAlgorithm.ES256)
            val claims = Json.parseToJsonElement(verified.payload.decodeToString()).jsonObject
            assertEquals("origin:https://verifier.example", claims["aud"]?.jsonPrimitive?.content)
            assertEquals("dc_api", claims["response_mode"]?.jsonPrimitive?.content)
            assertEquals(buildJsonArray {
                add(buildJsonObject { put("possession", "other") })
                add(buildJsonObject { put("inherence", "other") })
            }, claims["amr"])
            assertEquals(1, fixture.provider.inspections)
            assertEquals(1, fixture.signatures)
            assertFails { fixture.submit(preview) } // Successful reviewed request is single-use.
        }
    }

    @Test
    fun platformConfirmedDcApiStillEnforcesNativeAuthorizationAndSingleUse() = test {
        for (policy in listOf(KeyUseAuthorizationPolicy.BiometricCurrentSet, KeyUseAuthorizationPolicy.None)) {
            val fixture = fixture()
            fixture.provider.policy = policy
            val preview = fixture.preview()
            val selections = preview.credentialOptions.map {
                PresentationCredentialSelection(it.queryId, it.credential.id)
            }
            suspend fun submit() = fixture.wallet.submitDigitalCredentialPresentation(
                preview.requestId,
                PresentationSelection(credentials = selections),
            )
            if (policy == KeyUseAuthorizationPolicy.None) {
                assertFailsWith<KeyUseAuthorizationException> { submit() }
                assertEquals(0, fixture.provider.inspections)
                assertEquals(0, fixture.signatures)
            } else {
                val response = submit()
                val vp = Json.parseToJsonElement(response.dataJson).jsonObject.getValue("vp_token")
                    .jsonObject.getValue("payment").jsonArray.single().jsonPrimitive.content
                val verified = CompactJws.verify(vp.substringAfterLast('~'), fixture.key, JwsAlgorithm.ES256)
                val claims = Json.parseToJsonElement(verified.payload.decodeToString()).jsonObject
                assertEquals("origin:https://verifier.example", claims["aud"]?.jsonPrimitive?.content)
                assertEquals("dc_api", claims["response_mode"]?.jsonPrimitive?.content)
                assertEquals(1, claims.getValue("transaction_data_hashes").jsonArray.size)
                assertEquals(1, fixture.provider.inspections)
                assertEquals(1, fixture.signatures)
                assertFails { submit() }
                assertEquals(1, fixture.signatures)
            }
        }
    }

    @Test
    fun malformedPaymentIsRejectedBeforeConsentOnUrlAndPlatformConfirmedPaths() = test {
        val fixture = fixture()
        val entry = """{"type":"urn:eudi:sca:payment:1","credential_ids":["payment"],"payload":{"transaction_id":"test","payee":{"name":"Shop","id":"merchant"},"currency":"EUR","amount":12.5,"recurrence":{}}}"""
            .encodeToByteArray().encodeToBase64Url()
        val request = JsonObject(fixture.request + ("transaction_data" to buildJsonArray { add(entry) }))
        // Preview admission must reject this even when the caller never requests additional app consent.
        assertFails {
            fixture.wallet.previewDigitalCredentialPresentation(DigitalCredentialRequest(
                protocol = DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
                dataJson = request.toString(), verifiedOrigin = "https://verifier.example",
            ))
        }
        val url = URLBuilder("openid4vp://authorize").apply {
            request.forEach { (name, value) ->
                parameters.append(name, if (value is JsonPrimitive) value.content else value.toString())
            }
            parameters["response_mode"] = "direct_post"
            parameters["client_id"] = "redirect_uri:https://verifier.example/response"
            parameters["response_uri"] = "https://verifier.example/response"
        }.buildString()
        assertIs<PresentationPreviewResult.Invalid>(fixture.wallet.previewPresentation(url))
        assertEquals(0, fixture.provider.inspections)
        assertEquals(0, fixture.signatures)
    }

    @Test
    fun appReviewedDcApiRejectsAnInvalidRevisionBeforeNativeAuthorization() = test {
        val fixture = fixture()
        val preview = fixture.preview()
        val selections = preview.credentialOptions.map {
            PresentationCredentialSelection(it.queryId, it.credential.id)
        }
        assertNotNull(fixture.wallet.prepareDigitalCredentialPaymentConsent(
            preview.requestId,
            PresentationSelection(credentials = selections),
        ))
        assertFailsWith<PaymentConsentException> {
            fixture.wallet.submitDigitalCredentialPresentation(
                preview.requestId,
                PresentationSelection(credentials = selections),
                paymentConsentRevision = "wrong",
            )
        }
        assertEquals(0, fixture.provider.inspections)
        assertEquals(0, fixture.signatures)
    }

    @Test
    fun ambiguousAndUnprotectedPoliciesAreRejectedBeforeSigning() = test {
        for (policy in listOf(
            KeyUseAuthorizationPolicy.None,
            KeyUseAuthorizationPolicy.BiometricAny,
            KeyUseAuthorizationPolicy.DeviceCredential(),
            KeyUseAuthorizationPolicy.BiometricOrDeviceCredential(),
        )) {
            val fixture = fixture()
            fixture.provider.policy = policy
            val preview = fixture.preview()
            assertFailsWith<KeyUseAuthorizationException> { fixture.submit(preview) }
            assertEquals(0, fixture.signatures, "$policy must not sign")
            assertEquals(0, fixture.provider.inspections)
        }
    }

    @Test
    fun timedKeyRequiresFreshAuthorizationForEveryPaymentAndUsesItsSigner() = test {
        val fixture = fixture()
        fixture.provider.policy = KeyUseAuthorizationPolicy.BiometricTimedReuse(10)
        fixture.provider.freshSupported = true
        repeat(2) {
            val response = fixture.submit(fixture.preview())
            val vp = Json.parseToJsonElement(response.dataJson).jsonObject.getValue("vp_token")
                .jsonObject.getValue("payment").jsonArray.single().jsonPrimitive.content
            val verified = CompactJws.verify(vp.substringAfterLast('~'), fixture.key, JwsAlgorithm.ES256)
            val claims = Json.parseToJsonElement(verified.payload.decodeToString()).jsonObject
            assertEquals(2, claims.getValue("amr").jsonArray.size)
        }
        assertEquals(2, fixture.provider.freshAuthorizations)
        assertEquals(2, fixture.provider.freshSignatures)
        assertEquals(0, fixture.signatures) // The ordinary signer must not silently reuse cached approval.
    }

    @Test
    fun timedKeyWithoutFreshCapabilityOrWithFailedApprovalCannotProduceAProof() = test {
        val fixture = fixture()
        fixture.provider.policy = KeyUseAuthorizationPolicy.BiometricTimedReuse(10)
        val preview = fixture.preview()
        assertFailsWith<KeyUseAuthorizationException> { fixture.submit(preview) }
        fixture.provider.freshSupported = true
        fixture.provider.freshFailure = KeyUseAuthorizationException(KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Cancelled")
        assertFailsWith<KeyUseAuthorizationException> { fixture.submit(preview) }
        assertEquals(0, fixture.signatures)
        assertEquals(0, fixture.provider.freshSignatures)
        fixture.provider.freshFailure = null
        fixture.submit(preview)
        assertEquals(3, fixture.provider.freshAuthorizations)
        assertEquals(1, fixture.provider.freshSignatures)
    }

    @Test
    fun unknownOrUnsuitableNativeFactsCannotBecomeAuthenticationClaims() = test {
        val good = eligibleFacts()
        for (facts in listOf(
            PlatformKeyFacts(),
            good.copy(origin = KeyOrigin.IMPORTED),
            good.copy(protection = KeyProtectionLevel.SOFTWARE),
            good.copy(securityLevel = KeySecurityLevel.UNKNOWN),
            good.copy(authorizationEvidence = KeyAuthorizationEvidence.UNKNOWN),
        )) {
            val incidents = mutableListOf<id.walt.wallet2.history.WalletHistoryEvent>()
            val fixture = fixture { incidents.add(it) }
            fixture.provider.facts = facts
            val preview = fixture.preview()
            assertFailsWith<KeyUseAuthorizationException> { fixture.submit(preview) }
            assertEquals(0, fixture.signatures)
            val incident = incidents.single()
            assertEquals("SecurityException", incident.type)
            assertEquals(id.walt.wallet2.history.HistoryReason.AuthenticationRejected, incident.facts.reason)
            assertEquals("Payment authentication", incident.facts.operation)
        }
    }

    @Test
    fun cancellationOrNativeFailureProducesNoResponseAndRetryRechecksEvidence() = test {
        val fixture = fixture()
        val preview = fixture.preview()
        fixture.signingFailure = CancellationException("Native authentication cancelled")
        assertFailsWith<CancellationException> { fixture.submit(preview) }
        assertEquals(1, fixture.provider.inspections)
        fixture.signingFailure = IllegalStateException("Native key disappeared")
        assertFailsWith<IllegalStateException> { fixture.submit(preview) }
        assertEquals(2, fixture.provider.inspections)
        fixture.signingFailure = null
        fixture.submit(preview)
        assertEquals(3, fixture.provider.inspections)
        assertEquals(3, fixture.signatures)
    }

    @Test
    fun ordinaryReviewedSubmissionAlsoUsesTheNativeEvidenceGate() = test {
        val fixture = fixture()
        fixture.provider.policy = KeyUseAuthorizationPolicy.None
        val url = URLBuilder("openid4vp://authorize").apply {
            fixture.request.forEach { (name, value) ->
                parameters.append(name, if (value is JsonPrimitive) value.content else value.toString())
            }
            parameters["response_mode"] = "direct_post"
            parameters["client_id"] = "redirect_uri:https://verifier.example/response"
            parameters["response_uri"] = "https://verifier.example/response"
        }.buildString()
        val preview = assertIs<PresentationPreviewResult.Ready>(fixture.wallet.previewPresentation(url)).preview
        val selections = preview.credentialOptions.map {
            PresentationCredentialSelection(it.queryId, it.credential.id)
        }
        val review = fixture.wallet.reviewPresentation(
            preview.previewHandle,
            PresentationSelection(credentials = selections),
        )
            assertNotNull(review.payment)
        assertFailsWith<KeyUseAuthorizationException> {
            fixture.wallet.submitPresentation(review)
        }
        assertEquals(0, fixture.signatures)
    }

    private class Fixture(val key: Key, val provider: FakeProvider, val request: JsonObject) {
        lateinit var wallet: Wallet
        var signatures = 0
        var signingFailure: Throwable? = null
        suspend fun preview(): DigitalCredentialPreview = wallet.previewDigitalCredentialPresentation(
            DigitalCredentialRequest(
                protocol = DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
                dataJson = request.toString(), verifiedOrigin = "https://verifier.example",
            ),
        )
        suspend fun submit(preview: DigitalCredentialPreview): DigitalCredentialResponse {
            val selections = preview.credentialOptions.map {
                PresentationCredentialSelection(it.queryId, it.credential.id)
            }
            val consent = assertNotNull(wallet.prepareDigitalCredentialPaymentConsent(
                preview.requestId,
                PresentationSelection(credentials = selections),
            ))
            return wallet.submitDigitalCredentialPresentation(
                preview.requestId,
                PresentationSelection(credentials = selections),
                paymentConsentRevision = consent.revision,
            )
        }
    }

    private suspend fun fixture(audit: id.walt.wallet2.history.WalletHistoryWriter? = null): Fixture {
        val software = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId("synthetic-native-holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
        )
        val descriptor = StoredKey.Managed(
            StoredKey.CURRENT_VERSION, software.id, software.spec, software.usages,
            ProviderId("synthetic-platform"), 1, BinaryData(byteArrayOf(1)),
            requireNotNull(software.capabilities.publicKeyExporter).exportPublicKey(),
        )
        lateinit var fixture: Fixture
        val key = object : ManagedKey {
            override val storedKey = descriptor
            override val capabilities = software.capabilities.copy(
                privateKeyExporter = null,
                signer = Signer { data, algorithm ->
                    fixture.signatures++
                    fixture.signingFailure?.let { throw it }
                    requireNotNull(software.capabilities.signer).sign(data, algorithm)
                },
            )
        }
        val provider = FakeProvider().apply { nativeSigner = requireNotNull(software.capabilities.signer) }
        val walletFixture = scaWalletFixture(key, provider, audit)
        fixture = Fixture(key, provider, walletFixture.request)
        fixture.wallet = walletFixture.wallet
        return fixture
    }

    private class FakeProvider : PlatformManagedKeyProvider {
        var policy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet
        var facts = eligibleFacts()
        var inspections = 0
        var freshSupported = false
        var freshFailure: Throwable? = null
        var freshAuthorizations = 0
        var freshSignatures = 0
        lateinit var nativeSigner: Signer
        override suspend fun <T> withFreshBiometricAuthorization(stored: StoredKey.Managed, operation: suspend (Signer) -> T): T {
            freshAuthorizations++
            if (!freshSupported) return super.withFreshBiometricAuthorization(stored, operation)
            freshFailure?.let { throw it }
            return operation(Signer { data, algorithm -> freshSignatures++; nativeSigner.sign(data, algorithm) })
        }
        override fun keyUseAuthorizationPolicy(stored: StoredKey.Managed) = policy
        override suspend fun keyFacts(stored: StoredKey.Managed): PlatformKeyFacts { inspections++; return facts }
        override suspend fun preflight(requirements: WalletKeyRequirements): KeyUseAuthorizationSupport = error("Not used")
        override suspend fun generateManagedKey(request: WalletKeyCreationRequest): ManagedKey = error("Not used")
        override suspend fun restoreManagedKey(stored: StoredKey.Managed): PlatformManagedKeyRestoration = error("Not used")
        override suspend fun deleteManagedKey(stored: StoredKey.Managed) = error("Not used")
    }

    private companion object {
        fun eligibleFacts() = PlatformKeyFacts(
            origin = KeyOrigin.GENERATED, securityLevel = KeySecurityLevel.SECURE_ENCLAVE,
            protection = KeyProtectionLevel.HARDWARE, authorizationEvidence = KeyAuthorizationEvidence.CREATION_RECORD,
        )
    }
}
