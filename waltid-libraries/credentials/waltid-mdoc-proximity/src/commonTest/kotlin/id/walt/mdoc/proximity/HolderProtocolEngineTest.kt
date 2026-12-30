@file:OptIn(
    ExperimentalSerializationApi::class,
    ExperimentalUnsignedTypes::class,
)

package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.certificate.x509.profile.EtsiPidProviderX509CertificateProfile.profileEtsiPidProviderCertificate
import id.walt.certificate.x509.profile.IsoIaCaRootX509CertificateProfile.profileIaCaRootCertificate
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.toCoseSigner
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.mdoc.readertrust.ReaderTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.io.bytestring.ByteString
import id.walt.cose.CoseKey
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequestInfo
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.edition2.deviceretrieval.DocRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.DocRequestInfo
import id.walt.mdoc.objects.edition2.deviceretrieval.ElementReference
import id.walt.mdoc.objects.edition2.deviceretrieval.ItemsRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.UseCase
import id.walt.mdoc.objects.edition2.document.DeviceAuth
import id.walt.mdoc.objects.elements.DeviceNameSpaces
import id.walt.mdoc.objects.elements.DeviceSignedItem
import id.walt.mdoc.objects.elements.DeviceSignedItemList
import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralEndpoint
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.BlePeripheralServerOptions
import id.walt.mdoc.objects.engagement.DeviceEngagement
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.objects.mso.KeyAuthorization
import id.walt.mdoc.objects.session.SessionData
import id.walt.mdoc.objects.session.SessionEstablishment
import id.walt.mdoc.objects.session.SessionStatusCode
import id.walt.mdoc.verification.MdocCertificateProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.kotlincrypto.hash.sha2.SHA256

class HolderProtocolEngineTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    @Test
    fun `EDeviceKeyBytes encoder accepts SPKI public keys and retains the complete tagged value`() = runTest {
        val deviceKey = agreementKey("edevice-key-bytes").withSpkiPublicExport()
        val context = EngagementContext(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            1_048_576,
            MdocEngagementMode.Qr,
        )
        val capabilities = MdocSessionCapabilities.forSession(context.profile, deviceKey, emptySet())
        val factory = MdocDeviceEngagementFactory()
        val engagement = factory.create(
            eDeviceKey = deviceKey,
            methods = listOf(DeviceRetrievalMethod.Nfc(1_024u, 1_024u)),
            context = context,
            capabilities = capabilities,
        )
        val engagementMap = assertIs<CborMap>(
            coseCompliantCbor.decodeFromByteArray<CborElement>(engagement.engagement.encodedCopy())
        )
        val security = assertIs<CborArray>(engagementMap.getValue(1))
        val exactEDeviceKeyBytes = coseCompliantCbor.encodeToByteArray(
            CborElement.serializer(),
            security[1],
        )

        assertContentEquals(exactEDeviceKeyBytes, factory.encodeEDeviceKeyBytes(deviceKey).toByteArray())
    }

    @Test
    fun `Device Engagement enforces placement-specific retrieval methods`() = runTest {
        val deviceKey = agreementKey("engagement-placement")
        val context = EngagementContext(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            1_048_576,
            MdocEngagementMode.Nfc,
        )
        val capabilities = MdocSessionCapabilities.forSession(context.profile, deviceKey, emptySet())
        val factory = MdocDeviceEngagementFactory()
        val readerOwnedBle = DeviceRetrievalMethod.Ble(
            centralMode = BleCentralMode(ByteArray(16)),
            peripheralEndpoint = BlePeripheralEndpoint.Reader(BlePeripheralServerOptions(psm = 0x81u)),
        )

        assertFailsWith<IllegalArgumentException> {
            factory.create(deviceKey, listOf(DeviceRetrievalMethod.NfcV2), context, capabilities)
        }
        val negotiated = factory.create(deviceKey, listOf(readerOwnedBle), context, capabilities)
        assertNull(negotiated.engagement.value.deviceRetrievalMethods)

        val qrContext = context.copy(engagementMode = MdocEngagementMode.Qr)
        val qrCapabilities = MdocSessionCapabilities.forSession(
            qrContext.profile,
            deviceKey,
            emptySet(),
        )
        assertFailsWith<IllegalArgumentException> {
            factory.create(deviceKey, listOf(readerOwnedBle), qrContext, qrCapabilities)
        }
        assertFailsWith<IllegalArgumentException> {
            factory.create(
                deviceKey,
                listOf(DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(ByteArray(16)))),
                qrContext,
                qrCapabilities,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            factory.create(
                deviceKey,
                listOf(DeviceRetrievalMethod.NfcV2, readerOwnedBle),
                context,
                capabilities,
                MdocDeviceEngagementPlacement.PROVISIONAL_NFC_V2,
            )
        }

        val engagement = factory.create(
            deviceKey,
            listOf(readerOwnedBle),
            context,
            capabilities,
            MdocDeviceEngagementPlacement.PROVISIONAL_NFC_V2,
        )
        assertEquals(listOf(readerOwnedBle), engagement.engagement.value.deviceRetrievalMethods)
    }

    @Test
    fun `fake reader completes repeated signature and MAC response exchanges`() = repeatedExchanges(noDataOnSecondRequest = false)

    @Test
    fun `empty second request preserves the first response and ends without further consent`() = repeatedExchanges(noDataOnSecondRequest = true)

    @Test
    fun signedReaderAndDeviceSignature() = readerExchange(mac = false, expected = ReaderVerdict.VERIFIED)

    @Test
    fun unsignedReaderAndDeviceMac() = readerExchange(mac = true, expected = ReaderVerdict.VERIFIED)

    @Test
    fun verifiedDocumentSurvivesDisconnectAfterResponse() =
        readerExchange(mac = true, expected = ReaderVerdict.VERIFIED, disconnectAfterResponse = true)

    @Test
    fun unrelatedRootCannotTrustPresentation() = readerExchange(mac = false, wrongRoot = true, expected = ReaderVerdict.UNTRUSTED)

    @Test
    fun expiredEmbeddedRootFailsIssuerAuthentication() =
        readerExchange(mac = false, fault = Fault.EXPIRED_ROOT, expected = ReaderVerdict.INVALID)

    @Test
    fun expiredOmittedRootFailsIssuerAuthentication() =
        readerExchange(mac = true, fault = Fault.EXPIRED_ROOT, expected = ReaderVerdict.INVALID)

    @Test
    fun trustedMdlWithNoncriticalSignerEkuReleasesNoClaims() =
        readerExchange(mac = false, fault = Fault.SIGNER_EKU, expected = ReaderVerdict.INVALID)

    @Test
    fun missingMandatoryFieldPreventsAcceptance() = readerExchange(mac = true, requireFamilyName = true, expected = ReaderVerdict.INCOMPLETE)

    @Test
    fun deviceMacForAnotherTranscriptCannotDiscloseClaims() = readerExchange(mac = true, fault = Fault.TRANSCRIPT, expected = ReaderVerdict.INVALID)

    @Test
    fun otherwiseValidMacWithUnprotectedCriticalHeadersFails() =
        readerExchange(mac = true, fault = Fault.MAC_HEADERS, expected = ReaderVerdict.INVALID)

    @Test
    fun alteredIssuerSignatureWithTrustedChainFails() =
        readerExchange(mac = false, fault = Fault.SIGNATURE, expected = ReaderVerdict.INVALID)

    @Test
    fun alteredClaimWithValidDeviceProofFails() =
        readerExchange(mac = false, fault = Fault.CLAIM, expected = ReaderVerdict.INVALID)

    @Test
    fun notYetValidMsoCannotReleaseClaims() =
        readerExchange(mac = true, fault = Fault.VALIDITY, expected = ReaderVerdict.INVALID)

    @Test
    fun omittedIacaAndSignerMustAgreeOnCountry() = readerExchange(true, ReaderVerdict.INVALID, fault = Fault.CA_COUNTRY)

    @Test
    fun signerMustInheritIacaState() = readerExchange(false, ReaderVerdict.INVALID, fault = Fault.CA_STATE)

    @Test
    fun disclosedCountryMustMatchSigner() = readerExchange(true, ReaderVerdict.INVALID, fault = Fault.SIGNED_COUNTRY)

    @Test
    fun disclosedJurisdictionMustMatchSignerStateWhenPresent() = readerExchange(true, ReaderVerdict.INVALID, fault = Fault.SIGNED_STATE)

    @Test
    fun textCannotAnswerAnAgeRequest() = readerExchange(false, ReaderVerdict.INVALID, fault = Fault.AGE_TYPE)

    @Test
    fun evenAuthorizedDeviceDataCannotAnswerAnIssuerAgeRequest() =
        readerExchange(true, ReaderVerdict.INVALID, fault = Fault.DEVICE_AGE)

    @Test
    fun inconsistentAgeAttestationsCannotAnswerARequest() = readerExchange(false, ReaderVerdict.INVALID, fault = Fault.AGE_CONFLICT)

    @Test
    fun invalidSecondDocumentSuppressesEarlierVerifiedClaims() =
        readerExchange(true, ReaderVerdict.INVALID, requireSecondDocument = true, fault = Fault.SECOND_DOCUMENT)

    private fun ReaderResult.outcomes() = policies.associate { it.policy to it.outcome }

    @Test
    fun everyLocalPolicyIsReported() = readerExchange(true, ReaderVerdict.VERIFIED) { result ->
        assertEquals(mapOf(
            ReaderPolicies.CERTIFICATE_PROFILE to ReaderPolicyOutcome.PASSED,
            ReaderPolicies.DOCUMENT_VALIDITY to ReaderPolicyOutcome.PASSED,
            ReaderPolicies.ISSUER_JURISDICTION to ReaderPolicyOutcome.PASSED,
        ), result.outcomes())
        assertFalse(result.revocationChecked)
    }

    @Test
    fun failedCertificateProfileNamesTheRuleAndKeepsOtherResults() =
        readerExchange(false, ReaderVerdict.INVALID, fault = Fault.SIGNER_EKU) { result ->
            val profile = result.policies.single { it.policy == ReaderPolicies.CERTIFICATE_PROFILE }
            assertEquals(ReaderPolicyOutcome.FAILED, profile.outcome)
            assertTrue(profile.detail.orEmpty().startsWith("iso-document-signer"), profile.detail)
            assertEquals(ReaderPolicyOutcome.PASSED, result.outcomes()[ReaderPolicies.DOCUMENT_VALIDITY])
        }

    @Test
    fun pidWithAnEtsiSignerIsVerifiedWithDefaultPolicies() =
        readerExchange(false, ReaderVerdict.VERIFIED, pidSigner = MdocCertificateProfile.ETSI_PID) { result ->
            assertTrue(result.policies.all { it.outcome == ReaderPolicyOutcome.PASSED }, result.policies.toString())
        }

    @Test
    fun pidWithAnMdlSignerFailsTheEtsiProfile() = readerExchange(false, ReaderVerdict.INVALID,
        pidSigner = MdocCertificateProfile.ISO_18013_5, failedCheck = "certificate_profile") { result ->
        val profile = result.policies.single { it.policy == ReaderPolicies.CERTIFICATE_PROFILE }
        assertTrue(profile.detail.orEmpty().contains("etsi-pid-provider"), profile.detail)
    }

    @Test
    fun certificateProfileCanBeTurnedOff() = readerExchange(false, ReaderVerdict.VERIFIED, fault = Fault.SIGNER_EKU,
        policies = ReaderPolicies(certificateProfile = false)) { result ->
        assertEquals(ReaderPolicyOutcome.SKIPPED, result.outcomes()[ReaderPolicies.CERTIFICATE_PROFILE])
    }

    @Test
    fun documentValidityCanBeTurnedOff() = readerExchange(true, ReaderVerdict.VERIFIED, fault = Fault.VALIDITY,
        policies = ReaderPolicies(documentValidity = false)) { result ->
        assertEquals(ReaderPolicyOutcome.SKIPPED, result.outcomes()[ReaderPolicies.DOCUMENT_VALIDITY])
    }

    @Test
    fun issuerJurisdictionCanBeTurnedOff() = readerExchange(true, ReaderVerdict.VERIFIED, fault = Fault.SIGNED_COUNTRY,
        policies = ReaderPolicies(issuerJurisdiction = false)) { result ->
        assertEquals(ReaderPolicyOutcome.SKIPPED, result.outcomes()[ReaderPolicies.ISSUER_JURISDICTION])
    }

    private val noPolicies = ReaderPolicies(certificateProfile = false, documentValidity = false, issuerJurisdiction = false)

    @Test
    fun issuerSignatureCannotBeTurnedOff() =
        readerExchange(false, ReaderVerdict.INVALID, fault = Fault.SIGNATURE, policies = noPolicies)

    @Test
    fun dataIntegrityCannotBeTurnedOff() =
        readerExchange(false, ReaderVerdict.INVALID, fault = Fault.CLAIM, policies = noPolicies)

    @Test
    fun deviceAuthenticationCannotBeTurnedOff() =
        readerExchange(true, ReaderVerdict.INVALID, fault = Fault.TRANSCRIPT, policies = noPolicies)

    @Test
    fun inactiveRootCannotBeTurnedOff() =
        readerExchange(true, ReaderVerdict.INVALID, fault = Fault.EXPIRED_ROOT, policies = noPolicies)

    private class StatusPolicy(private val answer: () -> ReaderPolicyOutcome) : ReaderDocumentPolicy {
        var calls = 0
        override val id = ReaderPolicies.CREDENTIAL_STATUS
        override suspend fun verify(
            document: id.walt.mdoc.objects.document.Document, issuerRoot: id.walt.certificate.x509.X509Certificate,
        ): ReaderDocumentPolicy.Decision {
            calls++
            return ReaderDocumentPolicy.Decision(answer())
        }
    }

    @Test
    fun passedStatusIsReportedAsChecked() = readerExchange(true, ReaderVerdict.VERIFIED,
        policies = ReaderPolicies(additional = listOf(StatusPolicy { ReaderPolicyOutcome.PASSED }))) { assertTrue(it.revocationChecked) }

    @Test
    fun revokedStatusSuppressesClaims() = readerExchange(true, ReaderVerdict.INVALID, failedCheck = ReaderPolicies.CREDENTIAL_STATUS,
        policies = ReaderPolicies(additional = listOf(StatusPolicy { ReaderPolicyOutcome.FAILED }))) { assertTrue(it.revocationChecked) }

    @Test
    fun unavailableStatusIsNeverVerified() = readerExchange(true, ReaderVerdict.INDETERMINATE,
        policies = ReaderPolicies(additional = listOf(StatusPolicy { ReaderPolicyOutcome.UNAVAILABLE }))) { assertFalse(it.revocationChecked) }

    @Test
    fun crashingPolicyIsNeverVerified() = readerExchange(true, ReaderVerdict.INDETERMINATE,
        policies = ReaderPolicies(additional = listOf(StatusPolicy { error("network") }))) { assertFalse(it.revocationChecked) }

    @Test
    fun documentWithoutStatusIsVerifiedButNotReportedAsChecked() = readerExchange(true, ReaderVerdict.VERIFIED,
        policies = ReaderPolicies(additional = listOf(StatusPolicy { ReaderPolicyOutcome.NOT_APPLICABLE }))) { assertFalse(it.revocationChecked) }

    @Test
    fun untrustedIssuerNeverTriggersAStatusRequest(): kotlinx.coroutines.test.TestResult {
        val status = StatusPolicy { ReaderPolicyOutcome.PASSED }
        return readerExchange(true, ReaderVerdict.UNTRUSTED, wrongRoot = true, policies = ReaderPolicies(additional = listOf(status))) {
            assertEquals(0, status.calls)
            assertEquals(ReaderPolicyOutcome.SKIPPED, it.outcomes()[ReaderPolicies.CREDENTIAL_STATUS])
        }
    }

    @Test
    fun rejectedDocumentNeverTriggersAStatusRequest(): kotlinx.coroutines.test.TestResult {
        val status = StatusPolicy { ReaderPolicyOutcome.PASSED }
        return readerExchange(false, ReaderVerdict.INVALID, fault = Fault.SIGNER_EKU, policies = ReaderPolicies(additional = listOf(status))) {
            assertEquals(0, status.calls)
        }
    }

    private val PID = "eu.europa.ec.eudi.pid.1"

    private enum class Fault(val check: String) {
        SIGNER_EKU("certificate_profile"),
        CA_COUNTRY("issuer_jurisdiction"), CA_STATE("issuer_jurisdiction"),
        SIGNED_COUNTRY("issuer_jurisdiction"), SIGNED_STATE("issuer_jurisdiction"),
        DEVICE_AGE("age_attestation"), AGE_TYPE("age_attestation"), AGE_CONFLICT("age_attestation"), SECOND_DOCUMENT("issuer_authentication"),
        TRANSCRIPT("device_authentication"), MAC_HEADERS("device_authentication"), SIGNATURE("issuer_authentication"),
        CLAIM("issuer_digests"), VALIDITY("mso_validity"), EXPIRED_ROOT("issuer_authentication")
    }

    @Test
    fun holderDenialReturnsNoClaims() = readerExchange(mac = false, decline = true, expected = ReaderVerdict.DECLINED)

    @Test
    fun secondRequiredDocumentCannotBeSilentlyOmitted() =
        readerExchange(mac = true, requireSecondDocument = true, expected = ReaderVerdict.INCOMPLETE)

    private fun readerExchange(
        mac: Boolean,
        expected: ReaderVerdict,
        wrongRoot: Boolean = false,
        requireFamilyName: Boolean = false,
        fault: Fault? = null,
        decline: Boolean = false,
        requireSecondDocument: Boolean = false,
        disconnectAfterResponse: Boolean = false,
        pidSigner: MdocCertificateProfile? = null,
        policies: ReaderPolicies = ReaderPolicies(),
        failedCheck: String? = fault?.check,
        inspect: (ReaderResult) -> Unit = { assertFalse(it.revocationChecked) },
    ) = realDispatcherTest {
        val namespace = if (pidSigner == null) MDL_NAMESPACE else PID
        val signing = setOf(KeyUsage.SIGN, KeyUsage.VERIFY)
        val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
        val rootKey = runtime.generateMdocTestKey("root", signing)
        suspend fun rootCertificate(key: Key) = X509CertificateUtil.createSelfSignedCertificate(key, algorithm) {
            val country = if (fault == Fault.CA_COUNTRY) "DE" else "AT"
            val state = if (fault == Fault.CA_STATE) ",ST=AT-7" else ""
            profileIaCaRootCertificate(issuerDn = "CN=Test IACA${if (pidSigner == null) "" else ",O=Test,OrganizationIdentifier=VATAT-U99999999"},C=$country$state", issuerEmailAddress = null, issuerUri = "https://issuer.example")
            if (fault == Fault.EXPIRED_ROOT) {
                val now = kotlin.time.Clock.System.now()
                validity = validity.copy(notBefore = now - 7200.seconds, notAfter = now - 3600.seconds)
            }
        }
        val root = rootCertificate(rootKey)
        val issuer = runtime.generateMdocTestKey("issuer", signing)
        val signer = X509CertificateUtil.createCertificate(rootKey, root, algorithm) {
            if (pidSigner == MdocCertificateProfile.ETSI_PID) {
                profileEtsiPidProviderCertificate(
                    subjectKey = issuer, subjectDn = "CN=PID provider,O=Test,OrganizationIdentifier=VATAT-U12345678,C=AT",
                    certificatePolicyOids = listOf("0.4.0.194112.1.1"), caIssuerUri = "https://issuer.example/ca",
                )
                extensionCrlDistributionPoints { addUriDistributionPoint("http://issuer.example/crl") }
            } else profileDocumentSignerCertificate(
                crlDistributionPointUri = "https://issuer.example/crl", issuerUri = "https://issuer.example",
                subjectKey = issuer, subjectDnCountryCode = "AT", subjectDnOrganizationName = "Test",
                subjectDnCommonName = "Document signer",
                subjectDnStateOrProvinceName = if (fault == Fault.SIGNED_STATE) "AT-7" else null,
            )
            if (fault == Fault.SIGNER_EKU) {
                extensionExtendedKeyUsage {
                    critical = false
                    addKeyUsage(ExtendedKeyUsageExtension.KeyUsage.mdlDS)
                }
            }
        }
        val holderKey = runtime.generateMdocTestKey("holder", if (mac) setOf(KeyUsage.KEY_AGREEMENT) else signing)
        val issued = MdocIssuer.issueUniversal(
            validFrom = if (fault == Fault.VALIDITY) kotlin.time.Clock.System.now() + 3600.seconds else null,
            issuerKey = issuer, signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = buildList {
                add(CoseCertificate(signer.encodedDer.toByteArray()))
                if (!mac) add(CoseCertificate(root.encodedDer.toByteArray()))
            },
            holderKey = (holderKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
            docType = if (pidSigner != null) PID else if (fault == Fault.CA_COUNTRY) "org.example.mdoc" else MDL_TYPE,
            keyAuthorizations = if (fault == Fault.DEVICE_AGE) KeyAuthorization(
                dataElements = mapOf(namespace to listOf("age_over_18")),
            ) else null,
            data = MdocIssuer.MdocUniversalIssuanceData(mapOf(namespace to JsonObject(buildMap {
                put("given_name", JsonPrimitive("Jane"))
                put("issuing_country", JsonPrimitive(if (fault == Fault.SIGNED_COUNTRY) "DE" else "AT"))
                put("issuing_jurisdiction", JsonPrimitive("AT-9"))
                put(if (mac) "age_over_16" else "age_over_21",
                    if (fault == Fault.AGE_TYPE) JsonPrimitive("true") else JsonPrimitive(!mac))
                if (fault == Fault.AGE_CONFLICT) put("age_over_15", JsonPrimitive(false))
            }))),
        )
        val source = id.walt.mdoc.parser.MdocParser.parseToEdition2Document(
            coseCompliantCbor.encodeToByteArray(issued).toHexString()
        )
        val readerIdentity = if (mac) null else {
            val signingKey = runtime.generateMdocTestKey("reader-auth", signing)
            val certificate = X509CertificateUtil.createSelfSignedCertificate(signingKey, algorithm) { subjectDn = "CN=Reader" }
            ReaderIdentity(listOf(certificate.encodedDer.toByteArray())) { signingKey.toCoseSigner(-7).sign(it) }
        }
        val anchor = if (wrongRoot) {
            rootCertificate(runtime.generateMdocTestKey("wrong", signing))
        } else root
        val reader = MdocReaderProtocolEngine(
            listOf(ReaderDocumentRequest(source.docType, if (pidSigner != null) listOf(ReaderElementRequest(namespace, "given_name")) else listOf(
                ReaderElementRequest(namespace, "given_name", intentToRetain = true),
                ReaderElementRequest(namespace, "age_over_18"),
                ReaderElementRequest(namespace, "family_name", required = requireFamilyName),
            ))) + if (requireSecondDocument) {
                listOf(ReaderDocumentRequest("org.example.other", listOf(ReaderElementRequest(namespace, "id"))))
            } else emptyList(), buildList {
                // The omitted IACA must be selected by its key even across a same-subject rollover.
                if (mac && !wrongRoot) add(rootCertificate(runtime.generateMdocTestKey("previous", signing)).encodedDer.toByteArray())
                add(anchor.encodedDer.toByteArray())
            }, readerIdentity, policies,
        )
        val deviceKey = agreementKey("device")
        val loop = FakeProximityLoopback.create(capacity = 0)
        val transport = GatedFakeTransportProvider(DeviceRetrievalMethod.Nfc(1024u, 1024u), loop.holder)
        val profile = MdocProximityProfile.ISO_18013_5_ED2_DIS_2026
        val holder = MdocHolderProtocolEngine(
            eDeviceKey = deviceKey,
            engagementSources = listOf(QrMdocEngagementSource(listOf(transport))),
            requestProcessor = object : MdocHolderRequestProcessor {
                override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview {
                    val request = context.request.value
                    val auth = ReaderAuthenticationVerifier(
                        ReaderTrustEvaluator { ReaderTrustDecision(ReaderTrustState.VALID_BUT_UNTRUSTED) },
                        setOf(Cose.Algorithm.ES256),
                    ).verify(request, context.transcript.value).documents.first()
                    if (mac) assertIs<ReaderAuthenticationResult.Absent>(auth) else assertIs<ReaderAuthenticationResult.Valid>(auth)
                    assertEquals(if (requireSecondDocument) 2 else 1, request.docRequests.size)
                    if (pidSigner == null) assertEquals(listOf(true, false, false), request.docRequests.first().itemsRequest.value.namespaces
                        .getValue(namespace).entries.map { it.value })
                    return preview(request)
                }

                override suspend fun resolve(context: MdocHolderRequestContext, preview: MdocRequestPreview): MdocResponseResolution {
                    val presentation = MdocDocumentPresentation(
                        source = source, holderKey = holderKey,
                        selectedIssuerElements = buildSet {
                            add(ElementReference(namespace, "given_name"))
                            add(ElementReference(namespace, if (mac) "age_over_16" else "age_over_21"))
                            if (fault == Fault.AGE_CONFLICT) add(ElementReference(namespace, "age_over_15"))
                            add(ElementReference(namespace, "issuing_country"))
                            add(ElementReference(namespace, "issuing_jurisdiction"))
                        },
                        deviceNameSpaces = if (fault == Fault.DEVICE_AGE) DeviceNameSpaces(mapOf(
                            namespace to DeviceSignedItemList(listOf(DeviceSignedItem("age_over_18", true))),
                        )) else DeviceNameSpaces(emptyMap()),
                        authentication = if (mac) MdocAuthenticationMethod.Mac(context.readerEphemeralKey.value)
                            else MdocAuthenticationMethod.Signature(),
                    )
                    val transcript = if (fault == Fault.TRANSCRIPT) {
                        SessionTranscript.forQr(byteArrayOf(1), context.readerEphemeralKey.encodedCopy())
                    } else context.transcript.value
                    val response = MdocResponseBuilder().buildResponse(listOf(presentation), transcript)
                    val outgoing = if (fault == Fault.MAC_HEADERS) {
                        val document = response.documents!!.single()
                        val signed = document.deviceSigned!!
                        val proof = (signed.deviceAuth as DeviceAuth.Mac).mac
                        val headers = proof.unprotected.copy(criticalHeaders = listOf(Cose.HeaderLabel.ALG))
                        val modified = signed.copy(deviceAuth = DeviceAuth.Mac(proof.copy(unprotected = headers)))
                        response.copy(documents = listOf(document.copy(deviceSigned = modified)))
                    } else if (fault == Fault.SECOND_DOCUMENT) {
                        val document = response.documents!!.single()
                        response.copy(documents = listOf(document, document.copy(docType = "org.example.other")))
                    } else response
                    val wire = coseCompliantCbor.encodeToByteArray(outgoing)
                    // Change one byte after both proofs exist, preserving the CBOR structure.
                    val target = when (fault) {
                        Fault.SIGNATURE -> issued.issuerAuth.signature
                        Fault.CLAIM -> "Jane".encodeToByteArray()
                        else -> null
                    }
                    if (target != null) {
                        val offset = (0..wire.size - target.size).single { start ->
                            target.indices.all { wire[start + it] == target[it] }
                        }
                        wire[offset] = (wire[offset].toInt() xor 1).toByte()
                    }
                    return MdocResponseResolution.Send(
                        ByteString(wire),
                        continuation = if (mac) MdocSessionContinuation.CONTINUE else MdocSessionContinuation.TERMINATE,
                        submissionBindingDigest = preview.submissionBindingDigest,
                    )
                }
            },
            consentHandler = MdocConsentHandler {
                if (decline) MdocConsentDecision.Deny(it.bindingToken) else MdocConsentDecision.Approve(it.bindingToken)
            },
            engagementContext = EngagementContext(profile, 1_048_576, MdocEngagementMode.Qr),
            capabilities = MdocSessionCapabilities.forSession(profile, deviceKey, emptySet()),
        )
        val progress = mutableListOf<ReaderProgress>()
        val exchange = async {
            val ready = holder.state.filterIsInstance<MdocHolderSessionState.EngagementReady>().first()
            val bytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(ready.qrPayload!!.removePrefix("mdoc:"))
            transport.connect()
            val connection = if (disconnectAfterResponse) object : ProximityConnection by loop.reader {
                override suspend fun receive(): ByteString? = loop.reader.receive()?.also {
                    loop.holder.close(ProximityCloseReason.PEER_DISCONNECTED)
                }
            } else loop.reader
            reader.run(bytes, MdocSessionHandover.Qr, connection) { progress.add(it) }
        }
        val holderResult = holder.run()
        when {
            disconnectAfterResponse -> assertEquals("peer_disconnected", assertIs<MdocHolderSessionResult.Failed>(holderResult).error.code)
            decline -> assertIs<MdocHolderSessionResult.Declined>(holderResult)
            else -> assertIs<MdocHolderSessionResult.Completed>(holderResult)
        }
        val result = exchange.await()
        val status = policies.additional.filterIsInstance<StatusPolicy>().singleOrNull()
        if (status != null) {
            assertEquals(status.calls, progress.count { it == ReaderProgress.CHECKING_STATUS })
            if (status.calls > 0) {
                assertTrue(progress.indexOf(ReaderProgress.VERIFYING) in 0 until progress.indexOf(ReaderProgress.CHECKING_STATUS))
            }
        }
        assertEquals(expected, result.verdict, result.failedCheck)
        inspect(result)
        if (expected == ReaderVerdict.INVALID) {
            assertEquals(requireNotNull(failedCheck), result.failedCheck)
            assertTrue(result.documents.isEmpty())
            return@realDispatcherTest
        }
        if (decline) {
            assertTrue(result.documents.flatMap { it.elements }.all { it.valueCbor == null })
            return@realDispatcherTest
        }
        if (requireSecondDocument) {
            assertEquals("missing", result.documents[1].elements.single().source)
            assertFalse(result.documents[1].trusted)
        }
        val document = result.documents.first()
        assertEquals(if (mac) "DeviceMac" else "DeviceSignature", document.authentication)
        assertContentEquals(byteArrayOf(0x64, 74, 97, 110, 101), document.elements.first().valueCbor)
        if (pidSigner != null) return@realDispatcherTest
        val age = document.elements[1]
        assertEquals("age_over_18", age.name)
        assertEquals(if (mac) "age_over_16" else "age_over_21", age.signedName)
        assertEquals(!mac, age.ageOver)
        assertEquals("issuer", age.source)
        assertEquals("missing", document.elements.last().source)
    }

    private fun repeatedExchanges(noDataOnSecondRequest: Boolean) = realDispatcherTest {
        val deviceKey = agreementKey("engine-device")
        val readerKey = agreementKey("engine-reader")
        val signatureHolderKey = runtime.generateMdocTestKey(
            "engine-signature-holder",
            setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
        val macHolderKey = runtime.generateMdocTestKey(
            "engine-mac-holder",
            setOf(KeyUsage.KEY_AGREEMENT),
        )
        val signatureSourceDocument = runtime.issueMdocTestDocument(signatureHolderKey)
        val macSourceDocument = runtime.issueMdocTestDocument(macHolderKey)
        val method = DeviceRetrievalMethod.Nfc(1_024u, 1_024u)
        val loopback = FakeProximityLoopback.create(capacity = 0)
        val holder = object : ProximityConnection by loopback.holder {
            override var kind = ProximityTransportKind.NFC
                private set
            private var received = 0
            override suspend fun receive(): ByteString? = loopback.holder.receive()?.also {
                // A hybrid may convey successive messages over different bearers.
                kind = if (received++ == 0) ProximityTransportKind.BLE else ProximityTransportKind.NFC
            }
        }
        val transport = GatedFakeTransportProvider(method, holder)
        val engagementContext = EngagementContext(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            1_048_576,
            MdocEngagementMode.Qr,
        )
        val capabilities = MdocSessionCapabilities.forSession(
            engagementContext.profile,
            deviceKey,
            setOf(MdocProtocolFeature.EXTENDED_REQUESTS),
        )
        val readerSession = readerSession(deviceKey, readerKey, method, engagementContext, capabilities)
        val firstEstablishment = ByteString(
            coseCompliantCbor.encodeToByteArray(
                SessionEstablishment(
                    ByteStringWrapper(readerSession.readerCose, readerSession.readerCoseBytes),
                    readerSession.cipher.encrypt(
                        encodeRequest(
                            listOf(signatureSourceDocument.docType, signatureSourceDocument.docType),
                            withUseCase = true,
                        )
                    ),
                )
            )
        )
        val secondRequest = ByteString(
            coseCompliantCbor.encodeToByteArray(
                SessionData(data = readerSession.cipher.encrypt(encodeRequest(macSourceDocument.docType)))
            )
        )
        var resolved = 0
        var consentCalls = 0
        val engine = MdocHolderProtocolEngine(
            eDeviceKey = deviceKey,
            engagementSources = listOf(QrMdocEngagementSource(listOf(transport))),
            requestProcessor = object : MdocHolderRequestProcessor {
                override suspend fun prepare(context: MdocHolderRequestContext): MdocRequestPreparation =
                    if (noDataOnSecondRequest && resolved == 1) MdocRequestPreparation.NoData
                    else super.prepare(context)
                override suspend fun preview(context: MdocHolderRequestContext) = preview(context.request.value)
                override suspend fun resolve(
                    context: MdocHolderRequestContext,
                    preview: MdocRequestPreview,
                ): MdocResponseResolution {
                    assertEquals(readerSession.readerCose, context.readerEphemeralKey.value)
                    assertContentEquals(readerSession.readerCoseBytes, context.readerEphemeralKey.encodedCopy())
                    val firstExchange = resolved++ == 0
                    val (source, holderKey, authentication) = if (firstExchange) {
                        Triple(
                            signatureSourceDocument,
                            signatureHolderKey,
                            MdocAuthenticationMethod.Signature(),
                        )
                    } else {
                        Triple(
                            macSourceDocument,
                            macHolderKey,
                            MdocAuthenticationMethod.Mac(context.readerEphemeralKey.value),
                        )
                    }
                    val presentation =
                            MdocDocumentPresentation(
                                source = source,
                                holderKey = holderKey,
                                selectedIssuerElements = setOf(ElementReference("org.example", "given_name")),
                                authentication = authentication,
                            )
                    val response = MdocResponseBuilder().buildResponse(
                        presentations = List(if (firstExchange) 2 else 1) { presentation },
                        transcript = context.transcript.value,
                    )
                    return MdocResponseResolution.Send(
                        ByteString(coseCompliantCbor.encodeToByteArray(response)),
                        continuation = if (firstExchange) {
                            MdocSessionContinuation.CONTINUE
                        } else {
                            MdocSessionContinuation.TERMINATE
                        },
                        submissionBindingDigest = preview.submissionBindingDigest,
                    )
                }
            },
            consentHandler = MdocConsentHandler {
                consentCalls++
                MdocConsentDecision.Approve(it.bindingToken)
            },
            engagementContext = engagementContext,
            capabilities = capabilities,
        )
        val reader = async {
            val engagement = engine.state.filterIsInstance<MdocHolderSessionState.EngagementReady>().first()
            val qrPayload = requireNotNull(engagement.qrPayload)
            val engagementBytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .decode(qrPayload.removePrefix("mdoc:"))
            assertContentEquals(readerSession.engagementBytes, engagementBytes)
            val decodedEngagement = coseCompliantCbor.decodeFromByteArray<DeviceEngagement>(engagementBytes)
            assertEquals(emptyList(), decodedEngagement.originInfos)
            assertEquals(true, decodedEngagement.capabilities?.extendedRequests)
            assertFalse(decodedEngagement.capabilities!!.readerAuthAll)

            transport.connect()
            engine.state.filterIsInstance<MdocHolderSessionState.Connecting>().first()
            loopback.reader.send(firstEstablishment)
            val signatureResponse = assertResponse(loopback.reader, readerSession.cipher, engine)
            assertEquals(MdocConnectedRoute(MdocEngagementMode.Qr, ProximityTransportKind.BLE), engine.connectedRoute)
            assertEquals(
                1,
                engine.state.filterIsInstance<MdocHolderSessionState.AwaitingNextRequest>()
                    .first().completedExchanges,
            )
            loopback.reader.send(secondRequest)
            val macResponse = assertResponse(
                loopback.reader,
                readerSession.cipher,
                engine,
                expectedStatus = SessionStatusCode.SESSION_TERMINATION,
            )
            val signatureDocuments = requireNotNull(signatureResponse.documents)
            assertEquals(2, signatureDocuments.size)
            signatureDocuments.forEach {
                assertIs<DeviceAuth.Signature>(it.deviceSigned!!.deviceAuth)
            }
            if (noDataOnSecondRequest) {
                assertEquals(null, macResponse.documents)
                assertEquals(0u, macResponse.status)
            } else {
                assertIs<DeviceAuth.Mac>(macResponse.documents!!.single().deviceSigned!!.deviceAuth)
            }
            readerSession.cipher.close()
        }

        val result = engine.run()
        reader.await()
        assertEquals(MdocConnectedRoute(MdocEngagementMode.Qr, ProximityTransportKind.NFC), engine.connectedRoute)

        if (noDataOnSecondRequest) {
            assertEquals(2, assertIs<MdocHolderSessionResult.NoData>(result).exchange)
            assertEquals(2, assertIs<MdocHolderSessionState.NoData>(engine.state.value).exchange)
        } else {
            assertEquals(2, assertIs<MdocHolderSessionResult.Completed>(result).exchanges)
            assertEquals(2, assertIs<MdocHolderSessionState.Completed>(engine.state.value).exchanges)
        }
        assertEquals(if (noDataOnSecondRequest) 1 else 2, resolved)
        assertEquals(resolved, consentCalls)
        assertFailsWith<IllegalStateException> { engine.run() }
    }

    @Test
    fun `application extensions display summary and authorized device data stay bound through consent`() =
        realDispatcherTest {
            val deviceKey = agreementKey("application-device")
            val readerKey = agreementKey("application-reader")
            val holderKey = runtime.generateMdocTestKey(
                "application-holder",
                setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
            val sourceDocument = runtime.issueMdocTestDocument(
                holderKey,
                KeyAuthorization(
                    dataElements = mapOf(
                        APPLICATION_NAMESPACE to listOf(APPLICATION_ELEMENT),
                    )
                ),
            )
            val loopback = FakeProximityLoopback.create()
            val method = DeviceRetrievalMethod.Nfc(1_024u, 1_024u)
            val engagementContext = EngagementContext(
                MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
                1_048_576,
                MdocEngagementMode.Qr,
            )
            val capabilities = MdocSessionCapabilities.forSession(
                engagementContext.profile,
                deviceKey,
                setOf(MdocProtocolFeature.EXTENDED_REQUESTS),
            )
            val readerSession = readerSession(deviceKey, readerKey, method, engagementContext, capabilities)
            val encodedRequest = encodeApplicationRequest(sourceDocument.docType)
            val establishment = ByteString(
                coseCompliantCbor.encodeToByteArray(
                    SessionEstablishment(
                        ByteStringWrapper(readerSession.readerCose, readerSession.readerCoseBytes),
                        readerSession.cipher.encrypt(encodedRequest),
                    )
                )
            )
            val profileResultDigest = digest("validated-profile-result")
            val submissionDigest = digest("application-submission")
            val applicationAuthorization = MdocApplicationAuthorization(
                profileId = "org.example.application:v1",
                displayTitle = "Confirm example authorization",
                details = listOf(
                    MdocApplicationAuthorizationDetail("amount", "Amount", "EUR 42.00"),
                    MdocApplicationAuthorizationDetail("recipient", "Recipient", "Example Shop"),
                ),
                resultBindingDigest = profileResultDigest,
            )
            var consentedAuthorization: MdocApplicationAuthorization? = null
            val engine = MdocHolderProtocolEngine(
                eDeviceKey = deviceKey,
                engagementSources = listOf(
                    QrMdocEngagementSource(listOf(FakeTransportProvider(method, loopback.holder)))
                ),
                requestProcessor = object : MdocHolderRequestProcessor {
                    override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview {
                        assertContentEquals(encodedRequest, context.request.encodedCopy())
                        val request = context.request.value
                        assertEquals(
                            CborString("checkout"),
                            request.deviceRequestInfo!!.value.extensions[APPLICATION_CONTEXT_EXTENSION],
                        )
                        assertEquals(
                            CborString("authorization-request"),
                            request.docRequests.single().itemsRequest.value.requestInfo!!
                                .extensions[APPLICATION_REQUEST_EXTENSION],
                        )
                        return preview(
                            request,
                            applicationAuthorizations = listOf(applicationAuthorization),
                            submissionBindingDigest = submissionDigest,
                        )
                    }

                    override suspend fun resolve(
                        context: MdocHolderRequestContext,
                        preview: MdocRequestPreview,
                    ): MdocResponseResolution {
                        assertEquals(
                            profileResultDigest,
                            preview.applicationAuthorizations.single().resultBindingDigest,
                        )
                        val response = MdocResponseBuilder().buildResponse(
                            presentations = listOf(
                                MdocDocumentPresentation(
                                    source = sourceDocument,
                                    holderKey = holderKey,
                                    selectedIssuerElements = setOf(ElementReference("org.example", "given_name")),
                                    deviceNameSpaces = DeviceNameSpaces(
                                        mapOf(
                                            APPLICATION_NAMESPACE to DeviceSignedItemList(
                                                listOf(DeviceSignedItem(APPLICATION_ELEMENT, "approved"))
                                            )
                                        )
                                    ),
                                    authentication = MdocAuthenticationMethod.Signature(),
                                )
                            ),
                            transcript = context.transcript.value,
                        )
                        return MdocResponseResolution.Send(
                            exactResponse = ByteString(coseCompliantCbor.encodeToByteArray(response)),
                            continuation = MdocSessionContinuation.TERMINATE,
                            submissionBindingDigest = preview.submissionBindingDigest,
                        )
                    }
                },
                consentHandler = MdocConsentHandler { prompt ->
                    consentedAuthorization = prompt.preview.applicationAuthorizations.single()
                    MdocConsentDecision.Approve(prompt.bindingToken)
                },
                engagementContext = engagementContext,
                capabilities = capabilities,
            )
            val reader = async {
                engine.state.filterIsInstance<MdocHolderSessionState.Connecting>().first()
                loopback.reader.send(establishment)
                val response = assertResponse(
                    loopback.reader,
                    readerSession.cipher,
                    engine,
                    expectedStatus = SessionStatusCode.SESSION_TERMINATION,
                )
                val deviceItem = response.documents!!.single().deviceSigned!!.namespaces.value
                    .entries.getValue(APPLICATION_NAMESPACE).entries.single()
                assertEquals(APPLICATION_ELEMENT, deviceItem.key)
                assertEquals("approved", deviceItem.value)
                readerSession.cipher.close()
            }

            val result = engine.run()
            reader.await()

            assertEquals(1, assertIs<MdocHolderSessionResult.Completed>(result).exchanges)
            val authorization = assertNotNull(consentedAuthorization)
            assertEquals("EUR 42.00", authorization.details.first().value)
            assertEquals(profileResultDigest, authorization.resultBindingDigest)
        }

    @Test
    fun `engagement sources must be present and have distinct modes`() = realDispatcherTest {
        val deviceKey = agreementKey("handover-contract-${deviceKeyCounter++}")
        val method = DeviceRetrievalMethod.Nfc(1_024u, 1_024u)
        val capabilities = MdocSessionCapabilities.forSession(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            deviceKey,
            emptySet(),
        )
        val processor = object : MdocHolderRequestProcessor {
            override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview =
                error("Not reached")
            override suspend fun resolve(
                context: MdocHolderRequestContext,
                preview: MdocRequestPreview,
            ): MdocResponseResolution = error("Not reached")
        }
        val consent = MdocConsentHandler { error("Not reached") }

        assertFailsWith<IllegalArgumentException> {
            MdocHolderProtocolEngine(
                deviceKey,
                emptyList(),
                processor,
                consent,
                EngagementContext(capabilities.profile, 1_024, MdocEngagementMode.Qr),
                capabilities,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            MdocHolderProtocolEngine(
                deviceKey,
                listOf(
                    QrMdocEngagementSource(
                        listOf(FakeTransportProvider(method, FakeProximityLoopback.create().holder))
                    ),
                    QrMdocEngagementSource(
                        listOf(FakeTransportProvider(method, FakeProximityLoopback.create().holder))
                    ),
                ),
                processor,
                consent,
                EngagementContext(
                    capabilities.profile,
                    1_024,
                    MdocEngagementMode.Nfc,
                ),
                capabilities,
            )
        }
        assertEquals(ProximityTransportKind.BLE, FakeTransportProvider(method, FakeProximityLoopback.create().holder).kind)
    }

    @Test
    fun `unexpected preview failure retains diagnostics without exposing exception text`() = realDispatcherTest {
        val cause = IllegalStateException("private request bytes")
        val run = runSingleRequestSession(previewFailure = cause)
        val result = assertIs<MdocHolderSessionResult.Failed>(run.result)
        assertEquals(cause.message, assertIs<IllegalStateException>(result.cause).message)
        assertEquals("request_processing_failed", result.error.code)
        assertEquals("The reader request could not be processed", result.error.message)
        assertEquals(0, run.resolveCalls)
    }

    @Test
    fun `stale consent and changed submission bindings fail closed before response`() = realDispatcherTest {
        val stale = runSingleRequestSession(
            consent = { MdocConsentDecision.Approve(ByteString(ByteArray(32))) },
        )
        assertEquals("stale_consent", stale.error.code)
        assertEquals(0, stale.resolveCalls)

        val changed = runSingleRequestSession(
            resolutionBinding = ByteString(ByteArray(32) { 0x7f }),
        )
        assertEquals("changed_submission", changed.error.code)
        assertEquals(1, changed.resolveCalls)
    }

    @Test
    fun `altered application profile result fails closed before response`() = realDispatcherTest {
        val previewAuthorization = applicationAuthorization("approved-application-result")
        val changed = runSingleRequestSession(
            applicationAuthorization = previewAuthorization,
            resolvedApplicationAuthorization = applicationAuthorization("changed-application-result"),
        )

        assertEquals("changed_submission", changed.error.code)
        assertEquals(1, changed.resolveCalls)
    }

    @Test
    fun `plaintext request limit is independent from the larger session-message limit`() = realDispatcherTest {
        val rejected = runSingleRequestSession(
            limits = MdocProximityLimits(maximumRequestBytes = 32),
        )
        assertEquals("request_too_large", rejected.error.code)
        assertEquals(0, rejected.resolveCalls)
    }

    @Test
    fun `peer disconnects and cumulative byte exhaustion fail before response authorization`() = realDispatcherTest {
        val disconnected = runSingleRequestSession(disconnectBeforeEstablishment = true)
        assertEquals("peer_disconnected", disconnected.error.code)
        assertEquals(0, disconnected.resolveCalls)

        val exhausted = runSingleRequestSession(
            limits = MdocProximityLimits(maximumCumulativeSessionBytes = 1),
        )
        assertEquals("session_byte_limit", exhausted.error.code)
        assertEquals(0, exhausted.resolveCalls)
    }

    @Test
    fun `conventional session rejects an NFCv2 sequence field precisely`() = realDispatcherTest {
        val rejected = runSingleRequestSession(establishmentSequence = 0u)

        assertEquals("unexpected_session_sequence", rejected.error.code)
        assertEquals(0, rejected.resolveCalls)
    }

    @Test
    fun `NFCv2 handover selects direction-local sequence numbers in the holder engine`() = realDispatcherTest {
        val deviceKey = agreementKey("nfc-v2-device")
        val readerKey = agreementKey("nfc-v2-reader")
        val loopback = FakeProximityLoopback.create()
        val context = EngagementContext(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            1_048_576,
            MdocEngagementMode.Nfc,
        )
        val capabilities = MdocSessionCapabilities.forSession(context.profile, deviceKey, emptySet())
        val engagement = MdocDeviceEngagementFactory().create(
            eDeviceKey = deviceKey,
            methods = listOf(DeviceRetrievalMethod.NfcV2),
            context = context,
            capabilities = capabilities,
            placement = MdocDeviceEngagementPlacement.PROVISIONAL_NFC_V2,
        )
        val engagementBytes = ByteString(engagement.engagement.encodedCopy())
        val handover = MdocSessionHandover.ProvisionalNfcV2(
            handoverSelect = ByteString(byteArrayOf(0x01)),
            handoverRequest = ByteString(byteArrayOf(0x02)),
        )
        val readerCose =
            (readerKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey()
        val readerCoseBytes = coseCompliantCbor.encodeToByteArray(CoseKey.serializer(), readerCose)
        val transcript = handover.createTranscript(engagementBytes, ByteString(readerCoseBytes))
        val readerCipher = MdocSessionCipher.establishForReader(
            readerKey,
            engagement.engagement.value.security.eDeviceKey.value,
            MdocCryptoHelper.buildSessionTranscriptBytes(transcript),
        )
        val establishment = ByteString(
            coseCompliantCbor.encodeToByteArray(
                SessionEstablishment(
                    eReaderKey = ByteStringWrapper(readerCose, readerCoseBytes),
                    data = readerCipher.encrypt(encodeRequest("org.example.nfc-v2")),
                    seq = 41u,
                )
            )
        )
        val source = FixedEngagementSource(
            MdocEngagedConnection(
                engagementMode = MdocEngagementMode.Nfc,
                deviceEngagement = engagementBytes,
                sessionHandover = handover,
                connection = loopback.holder,
                eDeviceKey = deviceKey,
            )
        )
        val engine = MdocHolderProtocolEngine(
            // The selected engagement key, rather than the default preparation key, must decrypt.
            eDeviceKey = readerKey,
            engagementSources = listOf(source),
            requestProcessor = object : MdocHolderRequestProcessor {
                override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview {
                    assertEquals(transcript, context.transcript.value)
                    assertContentEquals(
                        MdocCryptoHelper.buildSessionTranscriptBytes(transcript), context.transcript.encodedCopy(),
                    )
                    return preview(context.request.value)
                }

                override suspend fun resolve(
                    context: MdocHolderRequestContext,
                    preview: MdocRequestPreview,
                ): MdocResponseResolution = MdocResponseResolution.Send(
                    exactResponse = ByteString(
                        coseCompliantCbor.encodeToByteArray(DeviceResponse("1.0", status = 0u))
                    ),
                    continuation = MdocSessionContinuation.TERMINATE,
                    submissionBindingDigest = preview.submissionBindingDigest,
                )
            },
            consentHandler = MdocConsentHandler { MdocConsentDecision.Approve(it.bindingToken) },
            engagementContext = context,
            capabilities = capabilities,
        )
        val reader = async {
            engine.state.filterIsInstance<MdocHolderSessionState.Connecting>().first()
            loopback.reader.send(establishment)

            val response = coseCompliantCbor.decodeFromByteArray<SessionData>(
                requireNotNull(withTimeoutOrNull(5.seconds) { loopback.reader.receive() }).toByteArray()
            )
            assertEquals(0u, response.seq)
            assertEquals(
                0u,
                coseCompliantCbor.decodeFromByteArray<DeviceResponse>(
                    readerCipher.decrypt(requireNotNull(response.data))
                ).status,
            )
            assertEquals(SessionStatusCode.SESSION_TERMINATION, response.statusCode)
        }

        val result = engine.run()
        reader.await()
        readerCipher.close()

        assertEquals(1, assertIs<MdocHolderSessionResult.Completed>(result).exchanges)
    }

    @Test
    fun `an already closed connection cannot start application processing`() = realDispatcherTest {
        val result = runSingleRequestSession(
            onPreview = { error("Closed connection must not start preview") },
            closeAfterFirstReceive = true,
        )
        assertEquals("peer_disconnected", result.error.code)
        assertEquals(0, result.resolveCalls)
        assertEquals(0, result.responseMessages)
    }

    @Test
    fun `disconnect during review cancels consent without a holder action or response`() = realDispatcherTest {
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        val result = runSingleRequestSession(
            consent = {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled = true }
            },
            readerAfterRequest = { reader ->
                entered.await()
                reader.close(ProximityCloseReason.PEER_DISCONNECTED)
            },
        )
        assertEquals("peer_disconnected", result.error.code)
        assertTrue(cancelled)
        assertEquals(0, result.resolveCalls)
        assertEquals(0, result.responseMessages)
    }

    @Test
    fun `disconnect during preview cancels processing before consent`() = realDispatcherTest {
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        val result = runSingleRequestSession(
            onPreview = {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled = true }
            },
            consent = { error("A disconnected reader must not reach review") },
            readerAfterRequest = { reader ->
                entered.await()
                reader.close(ProximityCloseReason.PEER_DISCONNECTED)
            },
        )
        assertEquals("peer_disconnected", result.error.code)
        assertTrue(cancelled)
        assertEquals(0, result.resolveCalls)
        assertEquals(0, result.responseMessages)
    }

    @Test
    fun `disconnect during response authorization cancels signing without sending`() = realDispatcherTest {
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        val result = runSingleRequestSession(
            onResolve = {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled = true }
            },
            readerAfterRequest = { reader ->
                entered.await()
                reader.close(ProximityCloseReason.PEER_DISCONNECTED)
            },
        )
        assertEquals("peer_disconnected", result.error.code)
        assertTrue(cancelled)
        assertEquals(1, result.resolveCalls)
        assertEquals(0, result.responseMessages)
    }

    @Test
    fun `a denied consent decision cannot disclose credential data`() = realDispatcherTest {
        val denied = runSingleRequestSession(
            consent = { MdocConsentDecision.Deny(it.bindingToken) },
        )

        assertEquals(1, assertIs<MdocHolderSessionResult.Declined>(denied.result).exchange)
        assertEquals(0, denied.resolveCalls)
    }

    @Test
    fun `consent timeout and transport profile size limits fail with stable errors`() = realDispatcherTest {
        val timedOut = runSingleRequestSession(
            consent = { awaitCancellation() },
            timeouts = MdocProximityTimeouts(consent = 1.seconds),
        )
        assertEquals("consent_timeout", timedOut.error.code)
        assertEquals(0, timedOut.resolveCalls)

        val tooLarge = runSingleRequestSession(maximumTransportMessageBytes = 32)
        assertEquals("transport_message_limit", tooLarge.error.code)
        assertEquals(0, tooLarge.resolveCalls)
    }

    @Test
    fun `total session timeout is not misreported as the active phase timeout`() = realDispatcherTest {
        val timedOut = runSingleRequestSession(
            consent = { awaitCancellation() },
            timeouts = MdocProximityTimeouts(
                consent = 5.seconds,
                totalSession = 1.seconds,
            ),
        )

        assertEquals("session_timeout", timedOut.error.code)
        assertEquals(0, timedOut.resolveCalls)
    }

    @Test
    fun `QR engagement lifetime is not shortened by the transport connection timeout`() = realDispatcherTest {
        val result = runConnectionTimeoutSession(
            mode = MdocEngagementMode.Qr,
            qrPayload = "mdoc:test",
            timeouts = MdocProximityTimeouts(
                qrEngagementLifetime = 200.milliseconds,
                transportConnection = 20.milliseconds,
                totalSession = 1.seconds,
            ),
        )

        assertEquals("engagement_timeout", assertIs<MdocHolderSessionResult.Failed>(result).error.code)
    }

    @Test
    fun `NFC-only engagement retains the transport connection timeout`() = realDispatcherTest {
        val result = runConnectionTimeoutSession(
            mode = MdocEngagementMode.Nfc,
            qrPayload = null,
            timeouts = MdocProximityTimeouts(
                qrEngagementLifetime = 200.milliseconds,
                transportConnection = 20.milliseconds,
                totalSession = 1.seconds,
            ),
        )

        assertEquals("connection_timeout", assertIs<MdocHolderSessionResult.Failed>(result).error.code)
    }

    @Test
    fun `different per-document response limits use the strictest value`() = realDispatcherTest {
        val accepted = runSingleRequestSession(
            encodedRequest = encodeRequestWithResponseLimits(listOf(1_024u, 2_048u)),
        )
        assertEquals(1, assertIs<MdocHolderSessionResult.Completed>(accepted.result).exchanges)
        assertEquals(1, accepted.resolveCalls)

        val rejected = runSingleRequestSession(
            encodedRequest = encodeRequestWithResponseLimits(listOf(8u, 2_048u)),
        )
        assertEquals("reader_response_limit", rejected.error.code)
        assertEquals(1, rejected.resolveCalls)
    }

    /** WebCrypto promises must use real scheduling instead of test-scheduler virtual time. */
    private fun realDispatcherTest(block: suspend CoroutineScope.() -> Unit) = runTest {
        withContext(Dispatchers.Default, block)
    }

    private suspend fun assertResponse(
        connection: ProximityConnection,
        cipher: MdocSessionCipher,
        engine: MdocHolderProtocolEngine,
        expectedStatus: SessionStatusCode? = null,
    ): DeviceResponse {
        val bytes = withTimeoutOrNull(5.seconds) { connection.receive() }
            ?: error("No response from holder; state=${engine.state.value}")
        val responseMessage = coseCompliantCbor.decodeFromByteArray<SessionData>(bytes.toByteArray())
        assertEquals(expectedStatus, responseMessage.statusCode)
        val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(cipher.decrypt(responseMessage.data!!))
        assertEquals(0u, response.status)
        return response
    }

    private data class SessionRun(
        val result: MdocHolderSessionResult,
        val resolveCalls: Int,
        val responseMessages: Int,
    ) {
        val error: ProximityError get() = assertIs<MdocHolderSessionResult.Failed>(result).error
    }

    private suspend fun CoroutineScope.runSingleRequestSession(
        consent: suspend (MdocConsentPrompt) -> MdocConsentDecision = { MdocConsentDecision.Approve(it.bindingToken) },
        previewFailure: Exception? = null,
        applicationAuthorization: MdocApplicationAuthorization? = null,
        resolvedApplicationAuthorization: MdocApplicationAuthorization? = null,
        resolutionBinding: ByteString? = null,
        limits: MdocProximityLimits = MdocProximityLimits(),
        timeouts: MdocProximityTimeouts = MdocProximityTimeouts(),
        maximumTransportMessageBytes: Int = 8 * 1024 * 1024,
        disconnectBeforeEstablishment: Boolean = false,
        establishmentSequence: UInt? = null,
        encodedRequest: ByteArray = encodeRequest("org.example.rejected"),
        onPreview: suspend () -> Unit = {},
        onResolve: suspend () -> Unit = {},
        readerAfterRequest: suspend (FakeProximityConnection) -> Unit = {},
        closeAfterFirstReceive: Boolean = false,
    ): SessionRun {
        val deviceKey = agreementKey("rejected-device-${deviceKeyCounter++}")
        val readerKey = agreementKey("rejected-reader-${deviceKeyCounter++}")
        val loopback = FakeProximityLoopback.create()
        val method = DeviceRetrievalMethod.Nfc(1_024u, 1_024u)
        val engagementContext = EngagementContext(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            maximumTransportMessageBytes,
            MdocEngagementMode.Qr,
        )
        val capabilities = MdocSessionCapabilities.forSession(
            engagementContext.profile,
            deviceKey,
            setOf(MdocProtocolFeature.EXTENDED_REQUESTS),
        )
        val readerSession = readerSession(deviceKey, readerKey, method, engagementContext, capabilities)
        val establishment = ByteString(
            coseCompliantCbor.encodeToByteArray(
                SessionEstablishment(
                    ByteStringWrapper(readerSession.readerCose, readerSession.readerCoseBytes),
                    readerSession.cipher.encrypt(encodedRequest),
                    seq = establishmentSequence,
                )
            )
        )
        var resolveCalls = 0
        val holder = if (closeAfterFirstReceive) object : ProximityConnection by loopback.holder {
            override suspend fun receive(): ByteString? = loopback.holder.receive().also {
                loopback.holder.close(ProximityCloseReason.PEER_DISCONNECTED)
            }
        } else loopback.holder
        val engine = MdocHolderProtocolEngine(
            eDeviceKey = deviceKey,
            engagementSources = listOf(
                QrMdocEngagementSource(listOf(FakeTransportProvider(method, holder)))
            ),
            requestProcessor = object : MdocHolderRequestProcessor {
                override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview {
                    onPreview()
                    previewFailure?.let { throw it }
                    return preview(
                        context.request.value,
                        applicationAuthorizations = listOfNotNull(applicationAuthorization),
                        submissionBindingDigest = applicationAuthorization?.consentBindingDigest() ?: digest("preview"),
                    )
                }
                override suspend fun resolve(
                    context: MdocHolderRequestContext,
                    preview: MdocRequestPreview,
                ): MdocResponseResolution {
                    resolveCalls++
                    onResolve()
                    return MdocResponseResolution.Send(
                        ByteString(coseCompliantCbor.encodeToByteArray(DeviceResponse("1.0", status = 10u))),
                        continuation = MdocSessionContinuation.TERMINATE,
                        submissionBindingDigest = resolutionBinding
                            ?: resolvedApplicationAuthorization?.consentBindingDigest()
                            ?: preview.submissionBindingDigest,
                    )
                }
            },
            consentHandler = MdocConsentHandler { consent(it) },
            engagementContext = engagementContext,
            capabilities = capabilities,
            limits = limits,
            timeouts = timeouts,
        )
        val reader = async {
            val connecting = engine.state.filterIsInstance<MdocHolderSessionState.Connecting>().first()
            val engagementBytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .decode(requireNotNull(connecting.qrPayload).removePrefix("mdoc:"))
            assertContentEquals(readerSession.engagementBytes, engagementBytes)
            if (disconnectBeforeEstablishment) {
                loopback.reader.close(ProximityCloseReason.PEER_DISCONNECTED)
            } else {
                loopback.reader.send(establishment)
                readerAfterRequest(loopback.reader)
            }
            readerSession.cipher.close()
        }

        val result = engine.run()
        reader.await()
        var responseMessages = 0
        while (loopback.reader.receive() != null) responseMessages++
        return SessionRun(result, resolveCalls, responseMessages)
    }

    private suspend fun runConnectionTimeoutSession(
        mode: MdocEngagementMode,
        qrPayload: String?,
        timeouts: MdocProximityTimeouts,
    ): MdocHolderSessionResult {
        val deviceKey = agreementKey("connection-timeout-${deviceKeyCounter++}")
        val context = EngagementContext(
            MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
            1_048_576,
            mode,
        )
        return MdocHolderProtocolEngine(
            eDeviceKey = deviceKey,
            engagementSources = listOf(NeverConnectingEngagementSource(mode, qrPayload)),
            requestProcessor = object : MdocHolderRequestProcessor {
                override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview =
                    error("No request is reachable without a connection")

                override suspend fun resolve(
                    context: MdocHolderRequestContext,
                    preview: MdocRequestPreview,
                ): MdocResponseResolution = error("No request is reachable without a connection")
            },
            consentHandler = MdocConsentHandler { error("Consent is unreachable without a connection") },
            engagementContext = context,
            capabilities = MdocSessionCapabilities.forSession(context.profile, deviceKey, emptySet()),
            timeouts = timeouts,
        ).run()
    }

    private fun encodeRequest(docType: String): ByteArray = encodeRequest(listOf(docType))

    private fun encodeRequest(docTypes: List<String>, withUseCase: Boolean = false): ByteArray {
        val docRequests = docTypes.map { docType ->
            DocRequest.fromValues(docType, mapOf("org.example" to listOf("name")), intentToRetain = false)
        }
        val requestInfo = if (withUseCase) {
            DeviceRequestInfo(
                useCases = listOf(
                    UseCase(
                        mandatory = true,
                        purposeHints = mapOf("org.example.purpose" to 1),
                        documentSets = listOf(docRequests.indices.map(Int::toUInt)),
                    )
                )
            )
        } else null
        return coseCompliantCbor.encodeToByteArray(
            DeviceRequest(
                version = if (requestInfo == null) DeviceRequest.VERSION else DeviceRequest.VERSION_WITH_SIGNING,
                docRequests = docRequests,
                deviceRequestInfo = requestInfo?.let {
                    ByteStringWrapper(
                        it,
                        coseCompliantCbor.encodeToByteArray(DeviceRequestInfo.serializer(), it),
                    )
                },
            )
        )
    }

    private fun encodeRequestWithResponseLimits(responseLimits: List<UInt>): ByteArray {
        require(responseLimits.isNotEmpty())
        val docRequests = responseLimits.mapIndexed { index, maximumResponseSize ->
            val request = DocRequest.fromValues(
                docType = "org.example.response-limit-$index",
                requestedElements = mapOf("org.example" to listOf("name")),
                intentToRetain = false,
            )
            val itemsRequest = request.itemsRequest.value.copy(
                requestInfo = DocRequestInfo(maximumResponseSize = maximumResponseSize),
            )
            request.copy(
                itemsRequest = ByteStringWrapper(
                    itemsRequest,
                    coseCompliantCbor.encodeToByteArray(ItemsRequest.serializer(), itemsRequest),
                ),
            )
        }
        return coseCompliantCbor.encodeToByteArray(
            DeviceRequest(
                version = DeviceRequest.VERSION,
                docRequests = docRequests,
            )
        )
    }

    private fun preview(
        request: DeviceRequest,
        applicationAuthorizations: List<MdocApplicationAuthorization> = emptyList(),
        submissionBindingDigest: ByteString = digest("preview"),
    ): MdocRequestPreview {
        return MdocRequestPreview(
            request.docRequests.map { docRequest ->
                val items = docRequest.itemsRequest.value
                PreviewDocument(
                    items.docType,
                    listOf("credential"),
                    items.namespaces.flatMap { (namespace, values) ->
                        values.entries.map { PreviewElement(namespace, it.key, it.value) }
                    },
                )
            },
            purposeHints = request.deviceRequestInfo?.value?.useCases.orEmpty()
                .flatMap { it.purposeHints.orEmpty().entries }
                .associate { it.toPair() },
            applicationAuthorizations = applicationAuthorizations,
            submissionBindingDigest = submissionBindingDigest,
        )
    }

    private fun encodeApplicationRequest(docType: String): ByteArray {
        val request = DocRequest.fromValues(
            docType,
            mapOf("org.example" to listOf("given_name")),
            intentToRetain = false,
        )
        val itemsRequest = request.itemsRequest.value.copy(
            requestInfo = DocRequestInfo(
                extensions = mapOf(APPLICATION_REQUEST_EXTENSION to CborString("authorization-request")),
            )
        )
        val docRequest = request.copy(
            itemsRequest = ByteStringWrapper(
                itemsRequest,
                coseCompliantCbor.encodeToByteArray(ItemsRequest.serializer(), itemsRequest),
            )
        )
        val requestInfo = DeviceRequestInfo(
            extensions = mapOf(APPLICATION_CONTEXT_EXTENSION to CborString("checkout")),
        )
        return coseCompliantCbor.encodeToByteArray(
            DeviceRequest(
                version = DeviceRequest.VERSION_WITH_SIGNING,
                docRequests = listOf(docRequest),
                deviceRequestInfo = ByteStringWrapper(
                    requestInfo,
                    coseCompliantCbor.encodeToByteArray(DeviceRequestInfo.serializer(), requestInfo),
                ),
            )
        )
    }

    private fun digest(value: String): ByteString = ByteString(
        SHA256().digest(value.encodeToByteArray())
    )

    private fun applicationAuthorization(result: String) = MdocApplicationAuthorization(
        profileId = "org.example.application:v1",
        displayTitle = "Confirm example authorization",
        details = listOf(
            MdocApplicationAuthorizationDetail("amount", "Amount", "EUR 42.00"),
        ),
        resultBindingDigest = digest(result),
    )

    private data class ReaderSession(
        val engagementBytes: ByteArray,
        val readerCose: CoseKey,
        val readerCoseBytes: ByteArray,
        val cipher: MdocSessionCipher,
    )

    private suspend fun readerSession(
        deviceKey: Key,
        readerKey: Key,
        method: DeviceRetrievalMethod,
        context: EngagementContext,
        capabilities: MdocSessionCapabilities,
    ): ReaderSession {
        val engagement = MdocDeviceEngagementFactory().create(
            eDeviceKey = deviceKey,
            methods = listOf(method),
            context = context,
            capabilities = capabilities,
        )
        val readerCose =
            (readerKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey()
        val readerCoseBytes = coseCompliantCbor.encodeToByteArray(CoseKey.serializer(), readerCose)
        val transcript = SessionTranscript.forQr(engagement.engagement.encodedCopy(), readerCoseBytes)
        return ReaderSession(
            engagementBytes = engagement.engagement.encodedCopy(),
            readerCose = readerCose,
            readerCoseBytes = readerCoseBytes,
            cipher = MdocSessionCipher.establishForReader(
                readerKey,
                engagement.engagement.value.security.eDeviceKey.value,
                MdocCryptoHelper.buildSessionTranscriptBytes(transcript),
            ),
        )
    }

    private suspend fun agreementKey(id: String) =
        runtime.generateMdocTestKey(id, setOf(KeyUsage.KEY_AGREEMENT))

    private class GatedFakeTransportProvider(
        private val method: DeviceRetrievalMethod,
        private val connection: ProximityConnection,
    ) : ProximityTransportProvider {
        private val connected = CompletableDeferred<Unit>()

        override val kind: ProximityTransportKind = ProximityTransportKind.BLE

        fun connect() {
            connected.complete(Unit)
        }

        override suspend fun capability(context: EngagementContext): ProximityCapability =
            ProximityCapability(true, true, true, sessionSelected = true)

        override suspend fun prepare(
            context: EngagementContext,
            sessionScope: CoroutineScope,
        ): PreparedTransport = object : PreparedTransport {
            override val kind: ProximityTransportKind = ProximityTransportKind.BLE
            override val connectionMethod: DeviceRetrievalMethod = method

            override suspend fun awaitConnection(): ProximityConnection {
                connected.await()
                return connection
            }

            override suspend fun close(reason: ProximityCloseReason) {
                connection.close(reason)
            }
        }
    }

    private class FixedEngagementSource(
        private val engaged: MdocEngagedConnection,
    ) : MdocEngagementSource {
        override val modes: Set<MdocEngagementMode> = setOf(engaged.engagementMode)

        override suspend fun prepare(
            context: MdocEngagementPreparationContext,
            sessionScope: CoroutineScope,
        ): PreparedMdocEngagement = object : PreparedMdocEngagement {
            override val modes: Set<MdocEngagementMode> = this@FixedEngagementSource.modes
            override val readiness: MdocEngagementReadiness = MdocEngagementReadiness(
                qrPayload = null,
                availableTransports = setOf(engaged.connection.kind),
                unavailableTransports = emptyMap(),
            )

            override suspend fun awaitConnection(): MdocEngagedConnection = engaged

            override suspend fun close(reason: ProximityCloseReason) {
                engaged.connection.close(reason)
            }
        }
    }

    private class NeverConnectingEngagementSource(
        mode: MdocEngagementMode,
        private val qrPayload: String?,
    ) : MdocEngagementSource {
        override val modes: Set<MdocEngagementMode> = setOf(mode)

        override suspend fun prepare(
            context: MdocEngagementPreparationContext,
            sessionScope: CoroutineScope,
        ): PreparedMdocEngagement = object : PreparedMdocEngagement {
            override val modes: Set<MdocEngagementMode> = this@NeverConnectingEngagementSource.modes
            override val readiness: MdocEngagementReadiness = MdocEngagementReadiness(
                qrPayload = this@NeverConnectingEngagementSource.qrPayload,
                availableTransports = setOf(ProximityTransportKind.BLE),
                unavailableTransports = emptyMap(),
            )

            override suspend fun awaitConnection(): MdocEngagedConnection = awaitCancellation()

            override suspend fun close(reason: ProximityCloseReason) = Unit
        }
    }

    private companion object {
        const val APPLICATION_CONTEXT_EXTENSION = "org.example.applicationContext"
        const val APPLICATION_REQUEST_EXTENSION = "org.example.applicationRequest"
        const val APPLICATION_NAMESPACE = "org.example.application"
        const val APPLICATION_ELEMENT = "authorization_code"
        var deviceKeyCounter = 0
    }
}
