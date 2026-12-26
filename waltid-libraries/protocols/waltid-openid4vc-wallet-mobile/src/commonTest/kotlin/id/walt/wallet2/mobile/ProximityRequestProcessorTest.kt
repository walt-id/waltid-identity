@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.SubjectKeyIdentifierExtension.Companion.extensionSubjectKeyIdentifier
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.CoseContentType
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseKey
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.createAndSignDetached
import id.walt.cose.toCoseKey
import id.walt.cose.toCoseSigner
import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.MdocsCredential
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EdwardsCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.hpke.Hpke
import id.walt.crypto2.keys.HpkeCiphertext
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyCapabilities
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.Signer
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.encoding.ExactCbor
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequestInfo
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.edition2.deviceretrieval.EncryptionParameters
import id.walt.mdoc.objects.edition2.deviceretrieval.EncryptedDocumentsPlaintext
import id.walt.mdoc.objects.edition2.document.IssuerSigned as Edition2IssuerSigned
import id.walt.mdoc.parser.MdocParser
import id.walt.mdoc.objects.edition2.deviceretrieval.DocRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.DocRequestInfo
import id.walt.mdoc.objects.edition2.deviceretrieval.ReaderAuthenticationPayloads
import id.walt.mdoc.objects.edition2.deviceretrieval.UseCase
import id.walt.mdoc.objects.edition2.document.DeviceAuth
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.objects.mso.KeyAuthorization
import id.walt.mdoc.objects.session.SessionData
import id.walt.mdoc.objects.session.SessionEstablishment
import id.walt.mdoc.proximity.*
import id.walt.mdoc.proximity.MdocConsentDecision
import id.walt.mdoc.proximity.MdocConsentPrompt
import id.walt.mdoc.proximity.MdocHolderRequestContext
import id.walt.mdoc.proximity.MdocRequestPreparation
import id.walt.mdoc.proximity.MdocResponseResolution
import id.walt.mdoc.proximity.MdocSessionContinuation
import id.walt.mdoc.proximity.ProximityError as EngineProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.readertrust.ReaderAuthenticationScope
import id.walt.wallet2.data.HolderKeyBindingErrorCode
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.withImportedHolderKeyBinding
import id.walt.wallet2.history.HistoryEntry
import id.walt.wallet2.history.HistoryOutcome
import id.walt.wallet2.history.WalletHistoryEvent
import id.walt.wallet2.history.WalletHistoryStore
import id.walt.wallet2.mobile.proximity.ProximityAction
import id.walt.wallet2.mobile.proximity.ProximityActionResult
import id.walt.wallet2.mobile.proximity.ProximityApplicationAuthorization
import id.walt.wallet2.mobile.proximity.ProximityApplicationAuthorizationDetail
import id.walt.wallet2.mobile.proximity.ProximityApplicationProfile
import id.walt.wallet2.mobile.proximity.ProximityApplicationProfileInput
import id.walt.wallet2.mobile.proximity.ProximityApplicationProfileRegistry
import id.walt.wallet2.mobile.proximity.ProximityApplicationProfileResult
import id.walt.wallet2.mobile.proximity.ProximityApproval
import id.walt.wallet2.mobile.proximity.ProximityApprovalTiming
import id.walt.wallet2.mobile.proximity.trust.ProximityCertificateRevocationResult
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.trust.ProximityConfiguredReaderTrustEvaluator
import id.walt.wallet2.mobile.proximity.ProximityCoordinator
import id.walt.wallet2.mobile.proximity.ProximityCredentialOption
import id.walt.wallet2.mobile.proximity.ProximityCredentialStatus
import id.walt.wallet2.mobile.proximity.ProximityCredentialStatusEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlFetchResult
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlFetcher
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlRevocationEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlScope
import id.walt.wallet2.mobile.proximity.ProximityDeviceAuthenticationMethod
import id.walt.wallet2.mobile.proximity.ProximityDeviceAuthenticationPolicy
import id.walt.wallet2.mobile.proximity.ProximityDeviceSignedElement
import id.walt.wallet2.mobile.proximity.ProximityDocumentSubmission
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityErrorCategory
import id.walt.wallet2.mobile.proximity.ProximityHolderAuthorization
import id.walt.wallet2.mobile.proximity.ProximityHolderAuthorizationRequest
import id.walt.wallet2.mobile.proximity.ProximityPreparationResult
import id.walt.wallet2.mobile.proximity.ProximityProfile
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderCertificatePathState
import id.walt.wallet2.mobile.proximity.ProximityReaderPolicy
import id.walt.wallet2.mobile.proximity.ProximityReaderRevocationState
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderRevocationEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderRevocationPolicy
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustAnchor
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustConfiguration
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustEvaluator
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import id.walt.wallet2.mobile.proximity.ProximityRecovery
import id.walt.wallet2.status.WalletCredentialStatusService
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.wallet2.mobile.proximity.ProximityRequestProcessor
import id.walt.wallet2.mobile.proximity.ProximityRequestedElement
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximityReviewReason
import id.walt.wallet2.mobile.proximity.ProximitySessionOwner
import id.walt.wallet2.mobile.proximity.ProximitySharingPlan
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximitySubmission
import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedDocument
import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedRequest
import id.walt.wallet2.mobile.proximity.approvalError
import id.walt.wallet2.mobile.proximity.documentRequestIndex
import id.walt.wallet2.mobile.proximity.legalActions
import id.walt.wallet2.mobile.presentation.toReviewValueOrNull
import id.walt.wallet2.mobile.proximity.toWalletError
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.walt.x509.CertificateDer
import id.walt.x509.authorityKeyIdentifier
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.*
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalUnsignedTypes::class)
class ProximityRequestProcessorTest {
    @Test
    fun `inventory rejects an invalid mDL profile before offering it`() = runTest {
        withFixture(customizeCertificate = { extensions.remove(ExtendedKeyUsageExtension.OID) }) { fixture ->
            val processor = ProximityRequestProcessor(fixture.wallet, ProximityConfiguration(), setOf(Cose.Algorithm.ES256))
            assertFailsWith<ProximityException> { processor.preview(requestContext(fixture.readerEphemeralKey)) }
        }
    }

    @Test
    fun `generic Photo ID remains selectable without an ISO signer profile`() = runTest {
        val docType = "org.iso.23220.photoid.1"
        withFixture(docType = docType, customizeCertificate = { extensions.remove(ExtendedKeyUsageExtension.OID) }) { fixture ->
            val processor = ProximityRequestProcessor(fixture.wallet, ProximityConfiguration(), setOf(Cose.Algorithm.ES256))
            val request = DeviceRequest(version = DeviceRequest.VERSION, docRequests = listOf(
                DocRequest.fromValues(docType, mapOf("org.iso.18013.5.1" to listOf("family_name")), false)))
            val preview = processor.preview(requestContext(request, transcript(), fixture.readerEphemeralKey))
            val review = processor.review(MdocConsentPrompt(ByteString(ByteArray(32)), 1, preview))
            assertEquals(2, review.documents.single().credentialOptions.size)
        }
    }

    @Test
    fun `Appendix holder use-case matrix preserves request consent portrait and offline boundaries`() = runTest {
        data class Scenario(
            val id: String,
            val requested: List<String>,
            val disclosed: Set<String>,
            val expected: Set<String>,
        )

        val scenarios = listOf(
            Scenario(
                id = "UC_APPROVE_ALL_OFFLINE",
                requested = listOf("given_name", "family_name"),
                disclosed = setOf("given_name", "family_name"),
                expected = setOf("given_name", "family_name"),
            ),
            Scenario(
                id = "UC_REQUESTED_ONLY",
                requested = listOf("given_name"),
                disclosed = setOf("given_name"),
                expected = setOf("given_name"),
            ),
            Scenario(
                id = "UC_SELECTIVE_DENIAL",
                requested = listOf("given_name", "family_name"),
                disclosed = setOf("given_name"),
                expected = setOf("given_name"),
            ),
        )

        withFixture { fixture ->
            scenarios.forEachIndexed { index, scenario ->
                val request = DeviceRequest(
                    version = DeviceRequest.VERSION,
                    docRequests = listOf(
                        DocRequest.fromValues(
                            docType = "org.iso.18013.5.1.mDL",
                            requestedElements = mapOf("org.iso.18013.5.1" to scenario.requested),
                            intentToRetain = false,
                        )
                    ),
                )
                val context = requestContext(request, transcript(), fixture.readerEphemeralKey)
                val processor = ProximityRequestProcessor(
                    wallet = fixture.wallet,
                    configuration = ProximityConfiguration(),
                    readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
                )
                val preview = processor.preview(context)
                val prompt = MdocConsentPrompt(
                    bindingToken = ByteString(ByteArray(32) { (index + 16).toByte() }),
                    exchange = context.exchange,
                    preview = preview,
                )
                val review = processor.review(prompt)
                val option = review.documents.single().credentialOptions.first()
                assertEquals(
                    scenario.requested.toSet(),
                    option.requestedElements.map { it.elementIdentifier }.toSet(),
                    scenario.id,
                )
                val submission = ProximitySubmission(
                    documents = listOf(
                        ProximityDocumentSubmission(
                            requestIndex = 0,
                            credentialId = option.credentialId,
                            disclosedElements = scenario.disclosed.mapTo(linkedSetOf()) {
                                ProximityElementReference("org.iso.18013.5.1", it)
                            },
                        )
                    )
                )

                assertEquals(null, processor.accept(prompt, review.reviewId, submission), scenario.id)
                val resolution = assertIs<MdocResponseResolution.Send>(
                    processor.resolve(context, preview),
                    scenario.id,
                )
                val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(resolution.exactResponse.toByteArray())
                val returned = response.documents.orEmpty().single().issuerSigned.namespaces.orEmpty()
                    .values
                    .flatMap { it.entries }
                    .mapTo(linkedSetOf()) { it.value.elementIdentifier }

                assertEquals(scenario.expected, returned, scenario.id)
            }
        }
    }

    @Test
    fun `domestic namespace request returns every approved element exactly once`() = runTest {
        withFixture { fixture ->
            val request = DeviceRequest(
                version = DeviceRequest.VERSION,
                docRequests = listOf(
                    DocRequest.fromValues(
                        docType = "org.iso.18013.5.1.mDL",
                        requestedElements = mapOf(DOMESTIC_NAMESPACE to DOMESTIC_ELEMENTS),
                        intentToRetain = false,
                    )
                ),
            )
            val context = requestContext(request, transcript(), fixture.readerEphemeralKey)
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val preview = processor.preview(context)
            val prompt = MdocConsentPrompt(
                bindingToken = ByteString(ByteArray(32) { 22 }),
                exchange = context.exchange,
                preview = preview,
            )
            val review = processor.review(prompt)
            val option = review.documents.single().credentialOptions.first()
            assertEquals(
                DOMESTIC_ELEMENTS.toSet(),
                option.requestedElements.mapTo(linkedSetOf()) { it.elementIdentifier },
                "UC_DOMESTIC_DATA:review",
            )
            val submission = ProximitySubmission(
                documents = listOf(
                    ProximityDocumentSubmission(
                        requestIndex = 0,
                        credentialId = option.credentialId,
                        disclosedElements = option.requestedElements.mapTo(linkedSetOf()) {
                            ProximityElementReference(it.namespace, it.elementIdentifier)
                        },
                    )
                )
            )

            assertEquals(null, processor.accept(prompt, review.reviewId, submission), "UC_DOMESTIC_DATA:consent")
            val resolution = assertIs<MdocResponseResolution.Send>(processor.resolve(context, preview))
            val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(resolution.exactResponse.toByteArray())
            val namespaces = response.documents.orEmpty().single().issuerSigned.namespaces.orEmpty()
            val returnedIdentifiers = namespaces.getValue(DOMESTIC_NAMESPACE).entries
                .map { it.value.elementIdentifier }

            assertEquals(setOf(DOMESTIC_NAMESPACE), namespaces.keys, "UC_DOMESTIC_DATA:namespaces")
            assertEquals(DOMESTIC_ELEMENTS.toSet(), returnedIdentifiers.toSet(), "UC_DOMESTIC_DATA:elements")
            assertEquals(
                returnedIdentifiers.size,
                returnedIdentifiers.distinct().size,
                "UC_DOMESTIC_DATA:no duplicate identifier within namespace",
            )
        }
    }

    @Test
    fun `nested signed fields cannot hide each other in the review`() {
        fun claims(name: String) = CborArray(listOf(CborMap(mapOf(
            CborInteger(1) to CborString("first"), CborString(name) to CborString("second"),
        ))))
        assertEquals("""[{"1":"first","2":"second"}]""", claims("2").toReviewValueOrNull().toString())
        assertEquals(null, claims("1").toReviewValueOrNull())
    }

    @Test
    fun `ordinary and encrypted replies exclude stored extensions and preserve exact approved items`() = runTest {
        withFixture { fixture ->
            val recipient = fixture.runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                KeyId("recipient"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.KEY_AGREEMENT),
            ))
            val publicKey = assertIs<EncodedKey.Jwk>(recipient.capabilities.publicKeyExporter!!.exportPublicKey())
            val params = EncryptionParameters(publicKey.toCoseKey())
            val encoded = coseCompliantCbor.encodeToByteArray(params)
            val ordinary = unsignedRequest().docRequests.single()
            val encrypted = ordinary.copy(itemsRequest = ByteStringWrapper(ordinary.itemsRequest.value.copy(
                requestInfo = DocRequestInfo(docResponseEncryption = ByteStringWrapper(params, encoded)),
            )))
            val context = requestContext(DeviceRequest(DeviceRequest.VERSION, listOf(ordinary, encrypted)),
                transcript(), fixture.readerEphemeralKey)
            val expected = listOf("mdl-1", "mdl-2").mapIndexed { index, id ->
                val stored = fixture.wallet.findCredential(id)!!
                val source = MdocParser.parseToEdition2Document(requireNotNull(stored.credential.signed))
                val issuer = Edition2IssuerSigned.fromIssuerSignedLists(
                    source.issuerSigned.namespaces!!, source.issuerSigned.issuerAuth,
                    extensions = mapOf("issuerTracking" to CborString("private-$id")),
                )
                val bytes = if (index == 0) coseCompliantCbor.encodeToByteArray(source.copy(
                    issuerSigned = issuer, extensions = mapOf("documentTracking" to CborString("private-document")),
                )) else coseCompliantCbor.encodeToByteArray(issuer)
                val raw = bytes.encodeToBase64Url()
                fixture.wallet.addCredential(stored.copy(credential = CredentialParser.detectAndParse(raw).second))
                assertTrue(MdocParser.parseToEdition2Document(raw).issuerSigned.extensions.isNotEmpty())
                issuer.namespaces!!.getValue("org.iso.18013.5.1").entries.single { it.value.elementIdentifier == "given_name" }
            }
            val ids = setOf("mdl-1", "mdl-2")
            val profile = TestProfile("amount") {
                ProximityApplicationProfileResult.Recognized(profileAuthorization("amount").copy(
                    compatibleCredentialIds = ids,
                    deviceSignedElements = ids.mapIndexed { index, id ->
                        ProximityDeviceSignedElement(id, "org.example.application", "amount",
                            byteArrayOf((index + 1).toByte()).encodeToBase64Url())
                    },
                ))
            }
            val processor = processor(fixture, ProximityConfiguration(
                applicationProfiles = ProximityApplicationProfileRegistry(listOf(profile)),
            ))
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            assertTrue("Ada" !in review.toString())
            assertEquals(mapOf(
                "mdl-1" to """{"org.iso.18013.5.1":{"given_name":"Ada"}}""",
                "mdl-2" to """{"org.iso.18013.5.1":{"given_name":"Grace"}}""",
            ), review.issuerClaimsJson)
            val choice = ProximitySubmission(review.documents.mapIndexed { index, document ->
                ProximityDocumentSubmission(document.requestIndex, "mdl-${index + 1}",
                    setOf(ProximityElementReference("org.iso.18013.5.1", "given_name")))
            })
            assertNull(processor.accept(prompt, review.reviewId, choice))
            val response = decodeResponse(assertIs<MdocResponseResolution.Send>(processor.resolve(context, preview)))
            val sealed = response.encryptedDocuments!!.single()
            val opened = Hpke.openBase(
                recipientKey = recipient,
                ciphertext = HpkeCiphertext(Hpke.P256_HKDF_SHA256_AES_128_GCM, BinaryData(sealed.enc), BinaryData(sealed.cipherText)),
                info = coseCompliantCbor.encodeToByteArray(transcript().withDocumentEncryptionParameters(encoded)),
            )
            val decrypted = coseCompliantCbor.decodeFromByteArray<EncryptedDocumentsPlaintext>(opened)
            val documents = listOf(response.documents!!.single(), decrypted.documents!!.single())
            documents.forEachIndexed { index, document ->
                val item = document.issuerSigned.namespaces!!.values.single().entries.single()
                assertTrue(expected[index].serialized.contentEquals(item.serialized))
                val fields = document.deviceSigned!!.namespaces.value.entries
                assertEquals(setOf("org.example.application"), fields.keys)
                val amount = fields.values.single().entries
                assertEquals("amount", amount.single().key)
                assertEquals(index + 1L, (amount.single().value as Number).toLong())
            }
            assertEquals(listOf(emptySet(), emptySet()), documents.map { it.extensions.keys })
            assertEquals(listOf(emptySet(), emptySet()), documents.map { it.issuerSigned.extensions.keys })
        }
    }

    @Test
    fun `multiple DocRequests are independently reviewed authorized and returned`() = runTest {
        withFixture { fixture ->
            val request = DeviceRequest(
                version = DeviceRequest.VERSION,
                docRequests = listOf("given_name", "family_name").map { identifier ->
                    DocRequest.fromValues(
                        docType = "org.iso.18013.5.1.mDL",
                        requestedElements = mapOf("org.iso.18013.5.1" to listOf(identifier)),
                        intentToRetain = false,
                    )
                },
            )
            val context = requestContext(request, transcript(), fixture.readerEphemeralKey)
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val preview = processor.preview(context)
            val prompt = MdocConsentPrompt(
                bindingToken = ByteString(ByteArray(32) { 21 }),
                exchange = context.exchange,
                preview = preview,
            )
            val review = processor.review(prompt)
            val submission = ProximitySubmission(
                documents = review.documents.map { document ->
                    val option = document.credentialOptions.first()
                    ProximityDocumentSubmission(
                        requestIndex = document.requestIndex,
                        credentialId = option.credentialId,
                        disclosedElements = option.requestedElements.mapTo(linkedSetOf()) {
                            ProximityElementReference(it.namespace, it.elementIdentifier)
                        },
                    )
                }
            )

            assertEquals(null, processor.accept(prompt, review.reviewId, submission))
            val resolution = assertIs<MdocResponseResolution.Send>(processor.resolve(context, preview))
            val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(resolution.exactResponse.toByteArray())

            assertEquals(2, review.documents.size, "UC_MULTIPLE_REQUESTS:review")
            assertEquals(2, response.documents.orEmpty().size, "UC_MULTIPLE_REQUESTS:response")
            assertEquals(
                setOf(setOf("given_name"), setOf("family_name")),
                response.documents.orEmpty().mapTo(linkedSetOf()) { document ->
                    document.issuerSigned.namespaces.orEmpty().values
                        .flatMap { it.entries }
                        .mapTo(linkedSetOf()) { it.value.elementIdentifier }
                },
                "UC_MULTIPLE_REQUESTS:elements",
            )
        }
    }

    @Test
    fun `review retains authentication only for the satisfiable alternative document set`() = runTest {
        withFixture { fixture ->
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val request = DeviceRequest(
                version = DeviceRequest.VERSION_WITH_SIGNING,
                docRequests = listOf(
                    DocRequest.fromValues(
                        docType = "org.iso.18013.5.1.mDL",
                        requestedElements = mapOf("org.iso.18013.5.1" to listOf("given_name")),
                        intentToRetain = false,
                    ),
                    DocRequest.fromValues(
                        docType = "org.iso.23220.photoid.1",
                        requestedElements = mapOf("org.iso.23220.1" to listOf("portrait")),
                        intentToRetain = false,
                    ),
                ),
                deviceRequestInfo = ByteStringWrapper(
                    DeviceRequestInfo(
                        useCases = listOf(
                            UseCase(
                                mandatory = true,
                                documentSets = listOf(listOf(0u), listOf(1u)),
                            )
                        )
                    )
                ),
            )
            val context = requestContext(request, transcript(), fixture.readerEphemeralKey)

            val preview = processor.preview(context)
            val review = processor.review(
                MdocConsentPrompt(
                    bindingToken = ByteString(ByteArray(32) { 11 }),
                    exchange = context.exchange,
                    preview = preview,
                )
            )

            assertEquals(listOf(0), review.documents.map { it.requestIndex })
            assertEquals(listOf(0), review.useCases.single().documentRequestIndices)
            assertEquals(listOf(0), review.readerAuthentication.mapNotNull { it.scope.documentRequestIndex })
            assertEquals(
                listOf(0),
                assertNotNull(preview.readerAuthentication).documents.map { (it.scope as ReaderAuthenticationScope.Document).index },
            )
        }
    }

    @Test
    fun `review binds exact request profile constraint holder choice and response`() = runTest {
        withFixture { fixture ->
            val profile = RecordingProfile(compatibleCredentialId = "mdl-2")
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(
                    applicationProfiles = ProximityApplicationProfileRegistry(listOf(profile)),
                ),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val context = requestContext(fixture.readerEphemeralKey)
            val lowerPreview = processor.preview(context)
            val prompt = MdocConsentPrompt(
                bindingToken = ByteString(ByteArray(32) { 7 }),
                exchange = context.exchange,
                preview = lowerPreview,
            )

            val review = processor.review(prompt)

            val document = review.documents.single()
            val option = document.credentialOptions.single()
            assertEquals("mdl-2", option.credentialId)
            assertEquals(ProximityDeviceAuthenticationMethod.Signature, option.deviceAuthentication)
            assertEquals(false, option.requestedElements.single().intentToRetain)
            assertEquals("org.iso.18013.5.1.mDL", profile.input?.requestedDocuments?.single()?.docType)
            assertTrue(profile.input?.readerAuthentication.orEmpty().isNotEmpty())
            assertEquals("test-profile", review.applicationAuthorizations.single().profileId)

            val submission = ProximitySubmission(
                documents = listOf(
                    ProximityDocumentSubmission(
                        requestIndex = document.requestIndex,
                        credentialId = option.credentialId,
                        disclosedElements = option.requestedElements.mapTo(linkedSetOf()) {
                            ProximityElementReference(it.namespace, it.elementIdentifier)
                        },
                    )
                )
            )
            assertEquals(null, processor.accept(prompt, review.reviewId, submission))
            assertEquals(
                ProximityHolderAuthorization(
                    reviewId = review.reviewId,
                    exchange = 1,
                    requests = listOf(
                        ProximityHolderAuthorizationRequest(
                            requestIndex = document.requestIndex,
                            credentialId = option.credentialId,
                            deviceAuthentication = ProximityDeviceAuthenticationMethod.Signature,
                        )
                    ),
                ),
                processor.holderAuthorization(review.reviewId),
            )
            val resolution = assertIs<MdocResponseResolution.Send>(processor.resolve(context, lowerPreview))
            val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(resolution.exactResponse.toByteArray())
            assertIs<DeviceAuth.Signature>(response.documents?.single()?.deviceSigned?.deviceAuth)
            assertEquals(lowerPreview.submissionBindingDigest, resolution.submissionBindingDigest)
        }
    }

    @Test
    fun `signature preference falls back to MAC before review when the holder key cannot sign`() = runTest {
        withFixture(
            holderSpec = KeySpec.Ec(EcCurve.P256),
            holderUsages = setOf(KeyUsage.KEY_AGREEMENT),
        ) { fixture ->
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(
                    deviceAuthenticationPolicy =
                        ProximityDeviceAuthenticationPolicy.PreferSignature,
                ),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val context = requestContext(fixture.readerEphemeralKey)
            val lowerPreview = processor.preview(context)
            val prompt = MdocConsentPrompt(
                bindingToken = ByteString(ByteArray(32) { 8 }),
                exchange = context.exchange,
                preview = lowerPreview,
            )
            val review = processor.review(prompt)
            val option = review.documents.single().credentialOptions.first()
            assertEquals(ProximityDeviceAuthenticationMethod.Mac, option.deviceAuthentication)
            val submission = submissionFor(review, option)

            assertEquals(null, processor.accept(prompt, review.reviewId, submission))
            assertEquals(
                ProximityDeviceAuthenticationMethod.Mac,
                processor.holderAuthorization(review.reviewId).requests.single().deviceAuthentication,
            )
            val resolution = assertIs<MdocResponseResolution.Send>(processor.resolve(context, lowerPreview))
            val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(resolution.exactResponse.toByteArray())
            assertIs<DeviceAuth.Mac>(response.documents?.single()?.deviceSigned?.deviceAuth)
        }
    }

    @Test
    fun `strict signature policy does not switch to MAC`() = runTest {
        withFixture(
            holderSpec = KeySpec.Ec(EcCurve.P256),
            holderUsages = setOf(KeyUsage.KEY_AGREEMENT),
        ) { fixture ->
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(
                    deviceAuthenticationPolicy =
                        ProximityDeviceAuthenticationPolicy.SignatureOnly,
                ),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )

            val failure = assertFailsWith<ProximityException> {
                processor.prepare(requestContext(fixture.readerEphemeralKey))
            }

            assertNull(processor.takeUnsatisfiedRequest(1))
            assertEquals("holder_key_unavailable", failure.error.code)
        }
    }

    @Test
    fun `invalid persisted holder key binding uses stable safe error`() = runTest {
        withFixture { fixture ->
            val wallet = fixture.wallet.copy(
                credentialStores = listOf(
                    FailingCredentialStore(
                        HolderKeyBindingException(
                            code = HolderKeyBindingErrorCode.BINDING_INVALID,
                            credentialId = "corrupt-mdoc",
                            message = "sensitive persistence diagnostic",
                        )
                    )
                )
            )
            val processor = ProximityRequestProcessor(
                wallet = wallet,
                configuration = ProximityConfiguration(),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )

            val failure = assertFailsWith<ProximityException> {
                processor.preview(requestContext(fixture.readerEphemeralKey))
            }

            assertEquals("holder_key_unavailable", failure.error.code)
            assertTrue("sensitive persistence diagnostic" !in failure.error.message)
        }
    }

    @Test
    fun `equal leaf names under one authority stay distinct across document and whole request signatures`() = runTest {
        withFixture { fixture ->
            val first = ReaderCertificateProfileFixture.create(fixture.runtime)
            val second = ReaderCertificateProfileFixture.create(fixture.runtime, parent = first)
            val policy = ProximityConfiguredReaderTrustEvaluator(ProximityReaderTrustConfiguration(
                trustAnchors = listOf(ProximityReaderTrustAnchor(first.root.encodedDer.toByteArray().encodeToBase64Url(), "Shared CA"))
            ))
            val transcript = transcript()
            val document = authenticateDocument(requestWithNames("given_name"), transcript, second.readerKey,
                listOf(second.leaf, second.root).map { it.encodedDer.toByteArray() })
            val whole = CoseSign1.createAndSignDetached(
                protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
                unprotectedHeaders = CoseHeaders(x5chain = listOf(CoseCertificate(first.leaf.encodedDer.toByteArray()))),
                detachedPayload = ReaderAuthenticationPayloads.forAllDocuments(
                    transcript, document.docRequests.map { it.itemsRequest }, document.deviceRequestInfo,
                ),
                key = first.readerKey,
            )
            val context = requestContext(document.copy(version = DeviceRequest.VERSION_WITH_SIGNING, readerAuthAll = listOf(whole)),
                transcript, fixture.readerEphemeralKey)
            val unavailable = processor(fixture, ProximityConfiguration(
                readerTrustEvaluator = ProximityReaderTrustEvaluator { error("private diagnostic") },
            ))
            val failure = assertIs<MdocRequestPreparation.Rejected>(unavailable.prepare(context)).error.toWalletError()
            assertEquals(ProximityErrorCategory.Trust, failure.category)
            assertEquals("reader_trust_unavailable", failure.code)
            assertTrue("private diagnostic" !in failure.message)
            for (trustDocument in listOf(true, false)) {
                val processor = processor(fixture, ProximityConfiguration(
                    readerPolicy = ProximityReaderPolicy.RequireTrusted,
                    readerTrustEvaluator = ProximityReaderTrustEvaluator { evidence ->
                        if (!trustDocument && evidence.scope is ProximityReaderAuthenticationScope.Document)
                            ProximityReaderTrustDecision(ProximityReaderTrustState.ValidButUntrusted, displayName = "Claimed name")
                        else policy.evaluate(evidence)
                    },
                ))
                val review = processor.review(prompt(processor.preview(context), context.exchange))
                val (doc, all) = review.readerAuthentication
                assertEquals("Profile reader", all.displayName)
                assertEquals("Shared CA", all.authorityName)
                assertEquals(if (trustDocument) "Profile reader" else null, doc.displayName)
                assertTrue(doc.readerIndex != null && all.readerIndex != null && doc.readerIndex != all.readerIndex)
                assertEquals(null, review.trustedReaderName)
            }
        }
    }

    @Test
    fun `multiple whole-request authentications retain independent trust decisions`() = runTest {
        withFixture { fixture ->
            val observedIndices = mutableListOf<Int>()
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(
                    readerTrustEvaluator = ProximityReaderTrustEvaluator { evidence ->
                        observedIndices += evidence.authenticationIndex
                        if (evidence.authenticationIndex == 0) {
                            ProximityReaderTrustDecision(
                                state = ProximityReaderTrustState.Trusted,
                                certificatePath = ProximityReaderCertificatePathState.Valid,
                            )
                        } else {
                            ProximityReaderTrustDecision(
                                state = ProximityReaderTrustState.ValidButUntrusted,
                            )
                        }
                    },
                ),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val context = signedWholeRequestContext(fixture)
            val lowerPreview = processor.preview(context)
            val review = processor.review(
                MdocConsentPrompt(
                    bindingToken = ByteString(ByteArray(32) { 10 }),
                    exchange = context.exchange,
                    preview = lowerPreview,
                )
            )

            assertEquals(listOf(0, 1), observedIndices)
            val wholeRequest = review.readerAuthentication.filter {
                it.scope == ProximityReaderAuthenticationScope.WholeRequest
            }
            assertEquals(listOf(0, 1), wholeRequest.map { it.authenticationIndex })
            assertEquals(listOf(0, 0), wholeRequest.map { it.readerIndex })
            assertEquals(
                listOf(
                    ProximityReaderTrustState.Trusted,
                    ProximityReaderTrustState.ValidButUntrusted,
                ),
                wholeRequest.map { it.trust },
            )
        }
    }

    @Test
    fun `application profile failures use stable safe error codes`() = runTest {
        withFixture { fixture ->
            val context = requestContext(fixture.readerEphemeralKey)
            val scenarios = listOf(
                listOf(
                    TestProfile("registered") {
                        ProximityApplicationProfileResult.Recognized(
                            profileAuthorization("different")
                        )
                    }
                ) to "application_profile_invalid",
                listOf(
                    TestProfile("failing") { error("sensitive adapter diagnostic") }
                ) to "application_profile_failed",
                listOf(
                    TestProfile("first") {
                        ProximityApplicationProfileResult.Recognized(profileAuthorization("first"))
                    },
                    TestProfile("second") {
                        ProximityApplicationProfileResult.Recognized(profileAuthorization("second"))
                    },
                ) to "application_profile_ambiguous",
            )

            scenarios.forEach { (profiles, expectedCode) ->
                val processor = ProximityRequestProcessor(
                    wallet = fixture.wallet,
                    configuration = ProximityConfiguration(
                        applicationProfiles = ProximityApplicationProfileRegistry(profiles),
                    ),
                    readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
                )
                val failure = assertFailsWith<ProximityException> {
                    processor.preview(context)
                }
                assertEquals(expectedCode, failure.error.code)
                assertTrue("sensitive adapter diagnostic" !in failure.error.message)
            }
        }
    }

    @Test
    fun `status change after consent fails closed before response`() = runTest {
        withFixture { fixture ->
            var status = ProximityCredentialStatus.Valid
            val processor = ProximityRequestProcessor(
                wallet = fixture.wallet,
                configuration = ProximityConfiguration(
                    credentialStatusEvaluator = ProximityCredentialStatusEvaluator { status },
                ),
                readerAuthenticationAlgorithms = setOf(Cose.Algorithm.ES256),
            )
            val context = requestContext(fixture.readerEphemeralKey)
            val lowerPreview = processor.preview(context)
            val prompt = MdocConsentPrompt(
                bindingToken = ByteString(ByteArray(32) { 9 }),
                exchange = context.exchange,
                preview = lowerPreview,
            )
            val review = processor.review(prompt)
            val option = review.documents.single().credentialOptions.first()
            val submission = ProximitySubmission(
                listOf(
                    ProximityDocumentSubmission(
                        requestIndex = 0,
                        credentialId = option.credentialId,
                        disclosedElements = option.requestedElements.mapTo(linkedSetOf()) {
                            ProximityElementReference(it.namespace, it.elementIdentifier)
                        },
                    )
                )
            )
            assertEquals(null, processor.accept(prompt, review.reviewId, submission))

            status = ProximityCredentialStatus.Revoked

            val failure = assertFailsWith<ProximityException> {
                processor.resolve(context, lowerPreview)
            }
            assertEquals("credential_unavailable", failure.error.code)
        }
    }

    @Test
    fun `reader trust change after approval prevents response`() = runTest {
        withFixture { fixture ->
            var trusted = true
            val processor = processor(fixture, ProximityConfiguration(
                readerTrustEvaluator = ProximityReaderTrustEvaluator {
                    if (trusted) ProximityReaderTrustDecision(
                        ProximityReaderTrustState.Trusted,
                        certificatePath = ProximityReaderCertificatePathState.Valid,
                    ) else ProximityReaderTrustDecision(ProximityReaderTrustState.ValidButUntrusted)
                },
            ))
            val context = signedWholeRequestContext(fixture)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            assertEquals(null, processor.accept(prompt, review.reviewId, submissionFor(review, review.documents.single().credentialOptions.first())))
            trusted = false
            val failure = assertFailsWith<ProximityException> { processor.resolve(context, preview) }
            assertEquals("changed_submission", failure.error.code)
        }
    }

    @Test
    fun `application authorization change after approval prevents response`() = runTest {
        withFixture { fixture ->
            var authorization = profileAuthorization("changing-profile")
            val profile = TestProfile("changing-profile") { ProximityApplicationProfileResult.Recognized(authorization) }
            val processor = processor(fixture, ProximityConfiguration(
                applicationProfiles = ProximityApplicationProfileRegistry(listOf(profile)),
            ))
            val context = requestContext(fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            assertEquals(null, processor.accept(prompt, review.reviewId, submissionFor(review, review.documents.single().credentialOptions.single())))
            authorization = authorization.copy(details = listOf(ProximityApplicationAuthorizationDetail("amount", "Amount", "EUR 2.00")))
            val failure = assertFailsWith<ProximityException> { processor.resolve(context, preview) }
            assertEquals("changed_submission", failure.error.code)
        }
    }

    @Test
    fun `removing approved credential prevents substitution with another matching credential`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture)
            val context = requestContext(fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            val option = review.documents.single().credentialOptions.first()
            assertEquals(null, processor.accept(prompt, review.reviewId, submissionFor(review, option)))
            fixture.wallet.credentialStores.forEach { it.removeCredential(option.credentialId) }
            val failure = assertFailsWith<ProximityException> { processor.resolve(context, preview) }
            assertEquals("changed_submission", failure.error.code)
        }
    }

    @Test
    fun `review identity rejects replay and duplicate decisions while preserving next exchanges`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture)
            val owner = owner(fixture, processor)
            val firstContext = requestContext(fixture.readerEphemeralKey)
            val firstPreview = processor.preview(firstContext)
            val firstPrompt = prompt(firstPreview, 1)
            val firstDecision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(firstPrompt) }
            val firstReview = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            val submission = submissionFor(firstReview, firstReview.documents.single().credentialOptions.first())
                .copy(continueAfterResponse = true)
            val invalid = submission.copy(documents = submission.documents.map { it.copy(credentialId = "not-offered") })
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(firstReview.reviewId, invalid)))
            assertIs<ProximityState.ReviewRequired>(owner.state.value)
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Approve(firstReview.reviewId, submission)))
            assertIs<MdocConsentDecision.Approve>(firstDecision.await())
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(firstReview.reviewId, submission.copy(continueAfterResponse = false))))
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Decline(firstReview.reviewId)))
            val resolution = assertIs<MdocResponseResolution.Send>(processor.resolve(firstContext, firstPreview))
            assertEquals(MdocSessionContinuation.CONTINUE, resolution.continuation)

            val secondContext = requestContext(unsignedRequest(), transcript(), fixture.readerEphemeralKey, exchange = 2)
            val secondPreview = processor.preview(secondContext)
            val secondDecision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt(secondPreview, 2)) }
            val secondReview = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            assertNotEquals(firstReview.reviewId, secondReview.reviewId)
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(firstReview.reviewId, submission)))
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Decline(firstReview.reviewId)))
            owner.publish(ProximityState.AwaitingRequest(2))
            owner.publish(ProximityState.SendingResponse(1))
            owner.publish(ProximityState.AwaitingNextRequest(1))
            owner.publish(ProximityState.Completed(1, false))
            assertEquals(secondReview.reviewId, assertIs<ProximityState.ReviewRequired>(owner.state.value).review.reviewId)
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Decline(secondReview.reviewId)))
            assertIs<MdocConsentDecision.Deny>(secondDecision.await())
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Decline(secondReview.reviewId)))
            owner.publish(ProximityState.Completed(2, true))
            owner.publish(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026))
            assertIs<ProximityState.Completed>(owner.state.value)
        }
    }

    @Test
    fun `connection loss replaces pending review and rejects late approve or decline`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture)
            val owner = owner(fixture, processor)
            val preview = processor.preview(requestContext(fixture.readerEphemeralKey))
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt(preview, 1)) }
            val review = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            val submission = submissionFor(review, review.documents.single().credentialOptions.first())
            val failure = ProximityState.Failed(
                EngineProximityError.Transport("peer_disconnected", "The connection to the reader was lost").toWalletError(),
            )

            owner.publish(failure)
            decision.join()
            assertTrue(decision.isCancelled)
            assertEquals(failure, owner.state.value)
            assertEquals(ProximityErrorCategory.Transport, failure.error.category)
            assertEquals(ProximityRecovery.StartNewSession, failure.error.recovery)
            assertTrue(failure.legalActions.isEmpty())
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(review.reviewId, submission)))
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Decline(review.reviewId)))
            owner.publish(ProximityState.ReviewRequired(review))
            owner.publish(ProximityState.Completed(1, false))
            assertEquals(failure, owner.state.value)
        }
    }

    @Test
    fun `no-data terminal state rejects late observations and holder actions`() = runTest {
        withFixture { fixture ->
            val owner = owner(fixture, processor(fixture))
            val summary = ProximityUnsatisfiedRequest(listOf(ProximityUnsatisfiedDocument(0, "org.example.photoid",
            listOf(ProximityRequestedElement("org.example.identity", "portrait", true)))))
            owner.publish(ProximityState.AwaitingRequest(2))
            owner.publish(ProximityState.NoData(1, summary))
            assertIs<ProximityState.AwaitingRequest>(owner.state.value)
            owner.publish(ProximityState.NoData(2, summary))
            owner.publish(ProximityState.Completed(2, false))
            owner.publish(ProximityState.AwaitingRequest(3))
            assertEquals(ProximityState.NoData(2, summary), owner.state.value)
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Cancel))
        }
    }

    @Test
    fun `older engine observations never replace a dispatchable review or authorization`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture)
            val owner = owner(fixture, processor)
            val preview = processor.preview(requestContext(fixture.readerEphemeralKey))
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt(preview, 1)) }
            val review = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            owner.publish(ProximityState.AwaitingRequest(1))
            assertIs<ProximityState.ReviewRequired>(owner.state.value)
            owner.dispatch(ProximityAction.Approve(review.reviewId, submissionFor(review, review.documents.single().credentialOptions.first())))
            decision.await()
            owner.publish(ProximityState.AwaitingRequest(1))
            assertIs<ProximityState.AuthorizingHolderKey>(owner.state.value)
            owner.cancel()
        }
    }

    @Test
    fun `cross-session actions and cancellation cannot revive a pending review`() = runTest {
        withFixture { fixture ->
            val first = processor(fixture)
            val firstContext = requestContext(fixture.readerEphemeralKey)
            val firstPrompt = prompt(first.preview(firstContext), 1)
            val oldReview = first.review(firstPrompt)
            val second = processor(fixture)
            val owner = owner(fixture, second)
            val secondPreview = second.preview(firstContext)
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt(secondPreview, 1)) }
            val current = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            val submission = submissionFor(current, current.documents.single().credentialOptions.first())
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(oldReview.reviewId, submission)))
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Decline(oldReview.reviewId)))
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Cancel))
            decision.join()
            assertTrue(decision.isCancelled)
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(current.reviewId, submission)))
            owner.publish(ProximityState.SendingResponse(1))
            owner.publish(ProximityState.Failed(EngineProximityError.Policy("late", "Late failure").toWalletError()))
            assertEquals(ProximityState.Cancelled, owner.state.value)
            first.cancel()
        }
    }

    @Test
    fun `accepted choice survives input and exported review mutation during fresh-state suspension`() = runTest {
        withFixture { fixture ->
            val freshEntered = CompletableDeferred<Unit>()
            val resumeFresh = CompletableDeferred<Unit>()
            var suspendFresh = false
            val processor = processor(fixture, ProximityConfiguration(
                credentialStatusEvaluator = ProximityCredentialStatusEvaluator {
                    if (suspendFresh) { freshEntered.complete(Unit); resumeFresh.await() }
                    ProximityCredentialStatus.Valid
                },
            ))
            val context = requestContext(requestWithNames("given_name", "family_name"), transcript(), fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            val selected = linkedSetOf(ProximityElementReference("org.iso.18013.5.1", "given_name"))
            val documents = mutableListOf(ProximityDocumentSubmission(0, "mdl-1", selected))
            val submission = ProximitySubmission(documents, continueAfterResponse = true)
            assertEquals(null, processor.accept(prompt, review.reviewId, submission))
            val authorization = processor.holderAuthorization(review.reviewId)
            runCatching { (review.documents.single().credentialOptions as MutableList).clear() }
            val retainedReview = processor.review(prompt)
            assertEquals(setOf("mdl-1", "mdl-2"), retainedReview.documents.single().credentialOptions.map { it.credentialId }.toSet())
            suspendFresh = true
            val response = async { processor.resolve(context, preview) }
            freshEntered.await()
            selected += ProximityElementReference("org.iso.18013.5.1", "family_name")
            documents[0] = ProximityDocumentSubmission(0, "mdl-2", selected)
            runCatching { (review.documents.single().credentialOptions as MutableList).clear() }
            runCatching { (authorization.requests as MutableList).clear() }
            resumeFresh.complete(Unit)
            val sent = assertIs<MdocResponseResolution.Send>(response.await())
            assertEquals(MdocSessionContinuation.CONTINUE, sent.continuation)
            val disclosed = decodeResponse(sent).documents!!.single().issuerSigned.namespaces!!.getValue("org.iso.18013.5.1").entries
            assertEquals(listOf("given_name"), disclosed.map { it.value.elementIdentifier })
            assertEquals("Ada", assertIs<CborString>(disclosed.single().value.elementValue).value)
        }
    }

    @Test
    fun `approval before cancellation never accepts a later decline or sends a response`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture)
            val owner = owner(fixture, processor)
            val context = requestContext(fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt(preview, 1)) }
            val review = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            val submission = submissionFor(review, review.documents.single().credentialOptions.first())
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Approve(review.reviewId, submission)))
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Cancel))
            assertIs<MdocConsentDecision.Approve>(decision.await())
            assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Decline(review.reviewId)))
            assertFailsWith<IllegalArgumentException> { processor.resolve(context, preview) }
            assertEquals(ProximityState.Cancelled, owner.state.value)
        }
    }

    @Test
    fun `a cached warning changing during signing stops release with the same typed reason as a stale action`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val fixture = fixture(
            status = Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier("https://issuer.example/status"))),
            holderTransform = { original ->
                object : Key by original {
                    override val capabilities = original.capabilities.copy(signer = Signer { data, algorithm ->
                        entered.complete(Unit)
                        resume.await()
                        requireNotNull(original.capabilities.signer).sign(data, algorithm)
                    })
                }
            },
        )
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        try {
            fixture.wallet.configureCredentialStatusService { WalletCredentialStatusService(it, client = client) }
            val statuses = fixture.wallet.credentialStatuses()
            val context = requestContext(fixture.readerEphemeralKey)
            val processor = processor(fixture)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            val option = review.documents.single().credentialOptions.first()
            val choice = submissionFor(review, option)
            val ids = setOf(option.credentialId)
            val initial = statuses.selectedStatuses(ids).single()
            val stale = assertNotNull(processor.accept(prompt, review.reviewId, choice, mapOf(option.credentialId to "obsolete")))
            assertEquals("credential_status_review_changed", stale.code)
            assertEquals(ProximityErrorCategory.StaleSubmission, stale.category)
            assertEquals(ProximityRecovery.None, stale.recovery)
            assertNull(processor.accept(prompt, review.reviewId, choice, mapOf(option.credentialId to initial.presentation.advisoryRevision)))
            val failure = async { assertFailsWith<ProximityException> { processor.resolve(context, preview) } }
            entered.await()
            statuses.refresh(setOf(initial.reference))
            assertTrue(initial.presentation.advisoryRevision != statuses.selectedStatuses(ids).single().presentation.advisoryRevision)
            resume.complete(Unit)
            val terminal = failure.await().error.toWalletError()
            assertEquals(stale.code, terminal.code)
            assertEquals(stale.category, terminal.category)
            assertEquals(ProximityRecovery.StartNewSession, terminal.recovery)
        } finally {
            resume.complete(Unit)
            fixture.wallet.awaitCredentialStatusServiceClose()
            client.close()
            fixture.close()
        }
    }

    @Test
    fun `policy changes during protected signing prevent release`() = runTest {
        var afterPrompt: () -> Unit = {}
        withFixture(holderTransform = { original ->
            object : Key by original {
                override val capabilities = original.capabilities.copy(signer = Signer { data, algorithm ->
                    afterPrompt()
                    requireNotNull(original.capabilities.signer).sign(data, algorithm)
                })
            }
        }) { fixture ->
            val context = signedWholeRequestContext(fixture)
            for (change in listOf("unchanged", "status", "reader", "authorization")) {
                var signed = false
                afterPrompt = { signed = true }
                val profile = TestProfile("test") {
                    val title = if (signed && change == "authorization") "Changed" else "Original"
                    ProximityApplicationProfileResult.Recognized(profileAuthorization("test").copy(displayTitle = title))
                }
                val processor = processor(fixture, ProximityConfiguration(
                    credentialStatusEvaluator = ProximityCredentialStatusEvaluator {
                        if (signed && change == "status" && it.credentialId == "mdl-1") ProximityCredentialStatus.Revoked
                        else ProximityCredentialStatus.Valid
                    },
                    readerTrustEvaluator = ProximityReaderTrustEvaluator {
                        ProximityReaderTrustDecision(state = ProximityReaderTrustState.Trusted,
                            certificatePath = ProximityReaderCertificatePathState.Valid,
                            displayName = if (signed && change == "reader") "Changed" else "Reader")
                    },
                    applicationProfiles = ProximityApplicationProfileRegistry(listOf(profile)),
                ))
                val preview = processor.preview(context)
                val prompt = prompt(preview, 1)
                val review = processor.review(prompt)
                assertNull(processor.accept(prompt, review.reviewId, submissionFor(review, review.documents.single().credentialOptions.single())))
                if (change == "unchanged") assertIs<MdocResponseResolution.Send>(processor.resolve(context, preview))
                else {
                    val failure = assertFailsWith<ProximityException>(change) { processor.resolve(context, preview) }
                    assertEquals(if (change == "status") "application_profile_invalid" else "changed_submission", failure.error.code)
                }
                assertTrue(signed, change)
            }
        }
    }

    @Test
    fun `cancellation during protected signing clears approval and allows a fresh session`() = runTest {
        val signingEntered = CompletableDeferred<Unit>()
        val releaseSigning = CompletableDeferred<Unit>()
        var blockSigning = true
        withFixture(holderTransform = { original ->
            object : Key by original {
                override val capabilities: KeyCapabilities = original.capabilities.copy(signer = Signer { data, algorithm ->
                    if (blockSigning) { signingEntered.complete(Unit); releaseSigning.await() }
                    requireNotNull(original.capabilities.signer).sign(data, algorithm)
                })
            }
        }) { fixture ->
            val processor = processor(fixture)
            val owner = owner(fixture, processor)
            val context = requestContext(fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt(preview, 1)) }
            val review = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Approve(
                review.reviewId, submissionFor(review, review.documents.single().credentialOptions.first()),
            )))
            decision.await()
            val response = async { processor.resolve(context, preview) }
            signingEntered.await()
            owner.dispatch(ProximityAction.Cancel)
            response.cancelAndJoin()
            releaseSigning.complete(Unit)
            assertTrue(response.isCancelled)
            assertEquals(ProximityState.Cancelled, owner.state.value)
            blockSigning = false
            val fresh = processor(fixture)
            val freshPreview = fresh.preview(context)
            val freshPrompt = prompt(freshPreview, 1)
            val freshReview = fresh.review(freshPrompt)
            assertEquals(null, fresh.accept(freshPrompt, freshReview.reviewId, submissionFor(freshReview, freshReview.documents.single().credentialOptions.first())))
            assertIs<MdocResponseResolution.Send>(fresh.resolve(context, freshPreview))
        }
    }

    @Test
    fun `profile input and result projections cannot alter retained application authorization`() = runTest {
        val signingEntered = CompletableDeferred<Unit>()
        val releaseSigning = CompletableDeferred<Unit>()
        withFixture(holderTransform = { original ->
            object : Key by original {
                override val capabilities = original.capabilities.copy(signer = Signer { data, algorithm ->
                    signingEntered.complete(Unit)
                    releaseSigning.await()
                    requireNotNull(original.capabilities.signer).sign(data, algorithm)
                })
            }
        }) { fixture ->
            val details = mutableListOf(ProximityApplicationAuthorizationDetail("amount", "Amount", "EUR 1.00"))
            val compatible = linkedSetOf("mdl-1")
            val elements = mutableListOf(ProximityDeviceSignedElement(
                "mdl-1", "org.example.application", "amount", byteArrayOf(0x01).encodeToBase64Url(),
            ))
            val returned = profileAuthorization("owned-profile").copy(details = details, compatibleCredentialIds = compatible, deviceSignedElements = elements)
            val unchanged = returned.copy(details = details.toList(), compatibleCredentialIds = compatible.toSet(),
                deviceSignedElements = elements.toList())
            val profile = object : ProximityApplicationProfile {
                override val id = "owned-profile"
                override suspend fun evaluate(input: ProximityApplicationProfileInput): ProximityApplicationProfileResult {
                    runCatching { (input.readerAuthentication as MutableList).clear() }
                    // The app still authorizes the original facts on the last check. Mutating previously
                    // returned collections must not change the retained selection or signed bytes.
                    return ProximityApplicationProfileResult.Recognized(if (releaseSigning.isCompleted) unchanged else returned)
                }
            }
            val processor = processor(fixture, ProximityConfiguration(applicationProfiles = ProximityApplicationProfileRegistry(listOf(profile))))
            val context = requestContext(fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            assertTrue(review.readerAuthentication.isNotEmpty())
            runCatching { (review.applicationAuthorizations.single().details as MutableList).clear() }
            val stable = processor.review(prompt)
            assertEquals("EUR 1.00", stable.applicationAuthorizations.single().details.single().value)
            assertEquals(null, processor.accept(prompt, stable.reviewId, submissionFor(stable, stable.documents.single().credentialOptions.single())))
            val response = async { processor.resolve(context, preview) }
            signingEntered.await()
            details[0] = ProximityApplicationAuthorizationDetail("amount", "Amount", "EUR 9.00")
            compatible += "mdl-2"
            elements[0] = elements[0].copy(valueCborBase64Url = byteArrayOf(0x09).encodeToBase64Url())
            releaseSigning.complete(Unit)
            val sent = assertIs<MdocResponseResolution.Send>(response.await())
            val deviceValues = decodeResponse(sent).documents!!.single().deviceSigned!!.namespaces.value.entries.getValue("org.example.application").entries
            assertEquals("amount", deviceValues.single().key)
            assertEquals(1L, (deviceValues.single().value as Number).toLong())
        }
    }

    @Test
    fun `mutating cached credential projections cannot replace authoritative signed claims`() = runTest {
        withFixture { fixture ->
            val original = assertIs<MdocsCredential>(fixture.wallet.findCredential("mdl-1")!!.credential)
            val cached = original.document.issuerSigned.namespaces!!
            (cached as MutableMap).clear()
            val processor = processor(fixture)
            val context = requestContext(fixture.readerEphemeralKey)
            val preview = processor.preview(context)
            val prompt = prompt(preview, 1)
            val review = processor.review(prompt)
            val option = review.documents.single().credentialOptions.single { it.credentialId == "mdl-1" }
            assertEquals(null, processor.accept(prompt, review.reviewId, submissionFor(review, option)))
            val sent = assertIs<MdocResponseResolution.Send>(processor.resolve(context, preview))
            val elements = decodeResponse(sent).documents!!.single().issuerSigned.namespaces!!.getValue("org.iso.18013.5.1").entries
            assertEquals("Ada", assertIs<CborString>(elements.single().value.elementValue).value)
        }
    }

    @Test
    fun `issuer identifier matches an intermediate AKI and malformed chains still fail validation`() = runTest {
        withFixture { fixture ->
            suspend fun key(name: String) = fixture.runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                KeyId(name), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            ))
            val rootKey = key("aki-root")
            val intermediateKey = key("aki-intermediate")
            val signerKey = key("aki-signer")
            val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
            val root = X509CertificateUtil.createSelfSignedCertificate(rootKey, algorithm) { subjectDn = "CN=AKI Root" }
            val intermediate = X509CertificateUtil.createCertificate(rootKey, root, algorithm) {
                subjectDn = "CN=AKI Intermediate"
                subjectPublicKey(intermediateKey)
                extensionBasicConstraints { critical = true; cA = true; pathLenConstraint = 0 }
                extensionKeyUsage { critical = true; addKeyUsage(KeyUsageExtension.KeyUsage.keyCertSign) }
                extensionSubjectKeyIdentifier()
            }
            val signer = X509CertificateUtil.createCertificate(intermediateKey, intermediate, algorithm) {
                profileDocumentSignerCertificate(
                    crlDistributionPointUri = "https://issuer.example/crl", issuerUri = "https://issuer.example",
                    subjectKey = signerKey, subjectDnCountryCode = "AT", subjectDnCommonName = "AKI Signer",
                )
            }
            val intermediateAki = requireNotNull(CertificateDer(intermediate.encodedDer.toByteArray()).authorityKeyIdentifier)
            val leafAki = requireNotNull(CertificateDer(signer.encodedDer.toByteArray()).authorityKeyIdentifier)
            assertFalse(intermediateAki.contentEquals(leafAki))
            val stored = fixture.wallet.findCredential("mdl-1")!!
            val existing = stored.credential as MdocsCredential
            val issuerSigned = MdocIssuer.issueUniversal(
                issuerKey = signerKey, signatureAlgorithm = Cose.Algorithm.ES256,
                issuerCertificate = listOf(signer, intermediate).map { CoseCertificate(it.encodedDer.toByteArray()) },
                holderKey = existing.documentMso.deviceKeyInfo.deviceKey,
                docType = existing.docType,
                data = MdocIssuer.MdocUniversalIssuanceData(mapOf("org.iso.18013.5.1" to JsonObject(mapOf("given_name" to JsonPrimitive("Ada"))))),
            )
            val document = Document(existing.docType, issuerSigned)
            suspend fun install(value: Document) {
                val signed = coseCompliantCbor.encodeToByteArray(Document.serializer(), value).encodeToBase64Url()
                fixture.wallet.addCredential(stored.copy(credential = CredentialParser.detectAndParse(signed).second))
            }
            install(document)
            fun context(aki: ByteArray): MdocHolderRequestContext {
                val ordinary = unsignedRequest()
                val requested = ordinary.docRequests.single()
                val constrained = requested.copy(itemsRequest = ByteStringWrapper(
                    requested.itemsRequest.value.copy(requestInfo = DocRequestInfo(issuerIdentifiers = listOf(aki))),
                ))
                return requestContext(ordinary.copy(docRequests = listOf(constrained)), transcript(), fixture.readerEphemeralKey)
            }
            val processor = processor(fixture)
            val matching = context(intermediateAki)
            val preview = processor.preview(matching)
            val review = processor.review(prompt(preview, 1))
            assertEquals(listOf("mdl-1"), review.documents.single().credentialOptions.map { it.credentialId })
            processor.cancel()
            val noMatch = assertFailsWith<ProximityException> { processor(fixture).preview(context(ByteArray(20) { 99 })) }
            assertEquals("request_unsatisfied", noMatch.error.code)
            val malformed = document.copy(issuerSigned = IssuerSigned.fromIssuerSignedLists(
                namespaces = issuerSigned.namespaces.orEmpty(), issuerAuth = issuerSigned.issuerAuth.copy(
                unprotected = issuerSigned.issuerAuth.unprotected.copy(x5chain = listOf(CoseCertificate(intermediate.encodedDer.toByteArray()))),
            )))
            install(malformed)
            val invalid = assertFailsWith<ProximityException> { processor(fixture).preview(matching) }
            assertEquals("credential_unavailable", invalid.error.code)
        }
    }

    @Test
    fun `unknown document and namespace requests return no data without consent`() = runTest {
        withFixture { fixture ->
            for ((id, request) in listOf(
                "mDL_MS_DR_UF_07" to DeviceRequest("unknown.document", mapOf("org.iso.18013.5.1" to listOf("given_name"))),
                "mDL_MS_DR_UF_10" to DeviceRequest("org.iso.18013.5.1.mDL", mapOf("unknown.namespace" to listOf("given_name"))),
            )) {
                val result = wireExchange(fixture, request)
                assertEquals(1, assertIs<MdocHolderSessionResult.NoData>(result.result, id).exchange)
                assertEquals(0, result.consentCalls, id)
                assertEquals(0u, result.response.status, id)
                assertEquals(null, result.response.documents, id)
                val document = assertNotNull(result.unsatisfiedRequest, id).documents.single()
                assertEquals(0, document.requestIndex, id)
                assertEquals(if (id.endsWith("07")) "unknown.document" else "org.iso.18013.5.1.mDL", document.docType, id)
                assertEquals(listOf(ProximityRequestedElement(
                    if (id.endsWith("07")) "org.iso.18013.5.1" else "unknown.namespace", "given_name", false,
                )), document.requestedElements, id)
            }
        }
    }

    @Test
    fun `unsatisfied context preserves repeated document types namespaces and retention without evaluating trust`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture, ProximityConfiguration(
                readerTrustEvaluator = ProximityReaderTrustEvaluator { error("No-match must not evaluate trust") },
            ))
            // This signature covers a different request. No-match must not start authentication/trust work.
            val authentication = signedWholeRequestContext(fixture).request.value.readerAuthAll
            val request = DeviceRequest(version = DeviceRequest.VERSION_WITH_SIGNING, docRequests = listOf(
                DocRequest.fromValues("missing.document", linkedMapOf("first.namespace" to listOf("名", "age")), intentToRetain = true),
                DocRequest.fromValues("missing.document", linkedMapOf("second.namespace" to listOf("portrait"), "third.namespace" to listOf("address")), intentToRetain = false),
            ), readerAuthAll = authentication)
            assertEquals(MdocRequestPreparation.NoData,
                processor.prepare(requestContext(request, transcript(), fixture.readerEphemeralKey, exchange = 2)))
            assertNull(processor.takeUnsatisfiedRequest(1))
            val summary = assertNotNull(processor.takeUnsatisfiedRequest(2))
            assertEquals(listOf(0, 1), summary.documents.map { it.requestIndex })
            assertEquals(listOf("missing.document", "missing.document"), summary.documents.map { it.docType })
            assertEquals(listOf(
                ProximityRequestedElement("first.namespace", "名", true),
                ProximityRequestedElement("first.namespace", "age", true),
            ), summary.documents[0].requestedElements)
            assertEquals(listOf(
                ProximityRequestedElement("second.namespace", "portrait", false),
                ProximityRequestedElement("third.namespace", "address", false),
            ), summary.documents[1].requestedElements)
            assertNull(processor.takeUnsatisfiedRequest(2))
            processor.cancel()
            assertEquals(2, summary.documents.size) // Terminal consumers retain the owned summary after cleanup.
        }
    }

    @Test
    fun `mandatory no match retains individually satisfiable documents and survives terminal cleanup`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture)
            val request = DeviceRequest(version = DeviceRequest.VERSION_WITH_SIGNING,
                docRequests = requestWithNames("given_name", "family_name").docRequests + DocRequest.fromValues("missing.document", mapOf("namespace" to listOf("name"))),
                deviceRequestInfo = ByteStringWrapper(DeviceRequestInfo(useCases = listOf(UseCase(
                    mandatory = true, documentSets = listOf(listOf(0u, 1u)),
                )))))
            val context = requestContext(request, transcript(), fixture.readerEphemeralKey, exchange = 2)
            assertEquals(MdocRequestPreparation.NoData, processor.prepare(context))
            val owner = owner(fixture, processor)
            val summary = assertNotNull(processor.takeUnsatisfiedRequest(2))
            owner.publish(ProximityState.NoData(2, summary))
            assertNull(processor.takeUnsatisfiedRequest(2))
            val terminal = assertIs<ProximityState.NoData>(owner.state.value)
            assertEquals(2, terminal.exchange)
            assertEquals(listOf("org.iso.18013.5.1.mDL", "missing.document"),
                terminal.unsatisfiedRequest.documents.map { it.docType })
            assertTrue(terminal.legalActions.isEmpty())
            owner.cancel()
            assertIs<ProximityState.NoData>(owner.state.value)
        }
    }

    @Test
    fun `new requests and cancellation clear unmatched request context`() = runTest {
        withFixture { fixture ->
            val unmatched = requestContext(DeviceRequest("missing.document", mapOf("namespace" to listOf("name"))),
                transcript(), fixture.readerEphemeralKey)
            val processor = processor(fixture)
            processor.prepare(unmatched)
            assertIs<MdocRequestPreparation.Review>(processor.prepare(requestContext(fixture.readerEphemeralKey)))
            assertNull(processor.takeUnsatisfiedRequest(1))
            processor.cancel()
            val cancelled = processor(fixture)
            cancelled.prepare(unmatched)
            cancelled.cancel()
            assertNull(cancelled.takeUnsatisfiedRequest(1))
        }
    }

    @Test
    fun `unmatched second request terminates without erasing the first approved encrypted response`() = runTest {
        withFixture { fixture ->
            val second = DeviceRequest("org.example.photoid", mapOf("org.example.identity" to listOf("portrait")), intentToRetain = true)
            val result = wireExchange(fixture, requestWithNames("given_name", "family_name"), followupRequest = second)
            assertEquals(2, assertIs<MdocHolderSessionResult.NoData>(result.result).exchange)
            assertEquals(1, result.consentCalls)
            val first = result.priorResponses.single()
            assertEquals(0u, first.status)
            val returned = first.documents!!.single().issuerSigned.namespaces!!.getValue("org.iso.18013.5.1").entries
            assertEquals(setOf("given_name", "family_name"), returned.map { it.value.elementIdentifier }.toSet())
            val events = fixture.observed.associateBy { it.id }.values
            assertTrue(events.first().links.matches(fixture.wallet.findCredential("mdl-1")!!))
            assertTrue(events.last().links.credentialIds.isEmpty())
            val transactions = events.map { it.facts }
            assertEquals(2, transactions.size)
            assertEquals(returned.map { it.value.elementIdentifier }.toSet(),
                transactions.first().constructed.map { it.path.last() }.toSet())
            assertTrue(transactions.first().disclosed.isEmpty())
            assertEquals(HistoryOutcome.DeliveryUnconfirmed, transactions.first().outcome)
            assertTrue(transactions.last().disclosed.isEmpty())
            assertEquals(HistoryOutcome.Failed, transactions.last().outcome)
            assertEquals(0u, result.response.status)
            assertNull(result.response.documents)
            val document = assertNotNull(result.unsatisfiedRequest).documents.single()
            assertEquals("org.example.photoid", document.docType)
            assertEquals(listOf(ProximityRequestedElement("org.example.identity", "portrait", true)), document.requestedElements)
        }
    }

    @Test
    fun `mixed known and unknown fields return only approved known elements over the encrypted session`() = runTest {
        withFixture { fixture ->
            for (denyFamilyName in listOf(false, true)) {
                val result = wireExchange(fixture, requestWithNames("given_name", "family_name", "unknown_element"), denyFamilyName = denyFamilyName)
                val id = if (denyFamilyName) "mDL_MS_DR_UF_13" else "mDL_MS_DR_UF_12"
                assertIs<MdocHolderSessionResult.Completed>(result.result, id)
                assertEquals(1, result.consentCalls, id)
                assertEquals(0u, result.response.status, id)
                val names = result.response.documents!!.single().issuerSigned.namespaces!!.getValue("org.iso.18013.5.1").entries
                    .map { it.value.elementIdentifier }.toSet()
                assertEquals(if (denyFamilyName) setOf("given_name") else setOf("given_name", "family_name"), names, id)
            }
        }
    }

    @Test
    fun `reader certificate profile failures return encrypted empty responses before consent`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val configuration = ProximityConfiguration(
                readerPolicy = ProximityReaderPolicy.RequireTrusted,
                readerTrustEvaluator = ProximityConfiguredReaderTrustEvaluator(ProximityReaderTrustConfiguration(
                    trustAnchors = listOf(ProximityReaderTrustAnchor(certificates.root.encodedDer.toByteArray().encodeToBase64Url())),
                )),
            )
            for (case in listOf("01", "02", "05", "07", "08", "09", "10", "11", "12", "13", "14", "15", "16")) {
                val modified = certificates.modified(case)
                val result = wireExchange(fixture, requestWithNames("given_name"), configuration,
                    authenticate = { request, transcript -> authenticateDocument(request, transcript, certificates.readerKey, listOf(modified)) })
                val id = "mDL_SM_mdocRAuth_UF_$case"
                assertIs<MdocHolderSessionResult.Failed>(result.result, id)
                assertEquals(0, result.consentCalls, id)
                assertEquals(0u, result.response.status, id)
                assertEquals(null, result.response.documents, id)
            }
            // The selected DIS permits leaf-first multi-certificate x5chain (unlike appendix UF_22).
            for (chain in listOf(listOf(certificates.leaf), listOf(certificates.leaf, certificates.root))) {
                val result = wireExchange(fixture, requestWithNames("given_name"), configuration,
                    authenticate = { request, transcript -> authenticateDocument(request, transcript, certificates.readerKey, chain.map { it.encodedDer.toByteArray() }) })
                assertIs<MdocHolderSessionResult.Completed>(result.result)
                assertEquals(1, result.consentCalls)
                assertEquals(0u, result.response.status)
                assertEquals(1, result.response.documents!!.size)
            }
        }
    }

    @Test
    fun `reader COSE profile failures return an encrypted response without disclosure`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val configuration = ProximityConfiguration(
                readerPolicy = ProximityReaderPolicy.RequireTrusted,
                readerTrustEvaluator = ProximityConfiguredReaderTrustEvaluator(ProximityReaderTrustConfiguration(
                    trustAnchors = listOf(ProximityReaderTrustAnchor(certificates.root.encodedDer.toByteArray().encodeToBase64Url())),
                )),
            )
            for (case in listOf("21", "23", "24", "25", "26", "27", "28")) {
                val result = wireExchange(fixture, requestWithNames("given_name"), configuration, authenticate = { request, transcript ->
                    val doc = request.docRequests.single()
                    val payload = ReaderAuthenticationPayloads.forDocument(transcript, doc.itemsRequest)
                    val protected = when (case) {
                        "23" -> CoseHeaders(contentType = CoseContentType.AsString("application/cbor"))
                        "24" -> CoseHeaders(algorithm = -37)
                        else -> CoseHeaders(algorithm = -7)
                    }
                    val headers = CoseHeaders(algorithm = if (case == "25") -7 else null,
                        x5chain = if (case == "21") emptyList() else listOf(CoseCertificate(certificates.leaf.encodedDer.toByteArray())))
                    val signed = CoseSign1.createAndSignDetached(protected, headers, payload, certificates.readerKey.toCoseSigner(-7))
                    val auth = when (case) {
                        "26" -> {
                            val wire = CborArray(listOf(CborByteString(signed.protected),
                                CborMap(mapOf(CborInteger(32) to CborByteString(certificates.leaf.encodedDer.toByteArray()))),
                                CborNull(), CborByteString(signed.signature)))
                            coseCompliantCbor.decodeFromByteArray<CoseSign1>(coseCompliantCbor.encodeToByteArray<CborElement>(wire))
                        }
                        "27" -> {
                            val altered = payload.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
                            val embedded = coseCompliantCbor.encodeToByteArray<CborElement>(CborArray(listOf(CborString("Signature1"),
                                CborByteString(signed.protected), CborByteString(byteArrayOf()), CborByteString(altered))))
                            CoseSign1.createAndSign(protected, headers, embedded, certificates.readerKey.toCoseSigner(-7))
                        }
                        "28" -> signed.copy(signature = signed.signature.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
                        else -> signed
                    }
                    request.copy(docRequests = listOf(doc.copy(readerAuth = auth)))
                })
                val id = "mDL_SM_mdocRAuth_UF_$case"
                assertIs<MdocHolderSessionResult.Failed>(result.result, id)
                assertEquals(0, result.consentCalls, id)
                assertTrue(result.response.status in setOf(0u, 10u), id)
                assertEquals(null, result.response.documents, id)
            }
        }
    }

    @Test
    fun `application CA revocation decision stops disclosure with the exact authenticated chain`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val chain = listOf(certificates.leaf, certificates.root).map { it.encodedDer.toByteArray() }
            var revocationCalls = 0
            val configuration = ProximityConfiguration(
                readerPolicy = ProximityReaderPolicy.RequireTrusted,
                readerTrustEvaluator = ProximityConfiguredReaderTrustEvaluator(ProximityReaderTrustConfiguration(
                    trustAnchors = listOf(ProximityReaderTrustAnchor(chain.last().encodeToBase64Url())),
                    revocationPolicy = ProximityReaderRevocationPolicy.Check(ProximityReaderRevocationEvaluator { evidence ->
                        assertEquals(chain.map { it.encodeToBase64Url() }, evidence.certificateChainDerBase64Url)
                        revocationCalls++
                        ProximityCertificateRevocationResult.Revoked("The reader CA was revoked")
                    }),
                )),
            )
            for (policy in ProximityReaderPolicy.entries) {
                val result = wireExchange(fixture, requestWithNames("given_name"), configuration.copy(readerPolicy = policy),
                    authenticate = { request, transcript -> authenticateDocument(request, transcript, certificates.readerKey, chain) })
                assertEquals("reader_revoked", assertIs<MdocHolderSessionResult.Failed>(result.result).error.code)
                assertEquals(0, result.consentCalls)
                assertEquals(0u, result.response.status)
                assertEquals(null, result.response.documents)
            }
            assertEquals(ProximityReaderPolicy.entries.size, revocationCalls)
        }
    }

    @Test
    fun `verified CRLs including revoked authorities govern disclosure over the encrypted session`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val goodCrl = certificates.crl()
            val revokedCrl = certificates.crl(listOf(certificates.root))
            val staleCrl = certificates.crl(thisUpdate = Clock.System.now() - 2.hours, nextUpdate = Clock.System.now() - 1.hours)
            val damagedCrl = goodCrl.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            for (scenario in CrlScenario.entries) {
                val requests = mutableListOf<String>()
                val client = HttpClient(MockEngine { request ->
                    val url = request.url.toString()
                    requests += url
                    val authority = url == "https://reader.example/ca-crl"
                    if (scenario == CrlScenario.Unavailable || (scenario == CrlScenario.LeafUnavailableAuthorityRevoked && !authority)) {
                        respond(byteArrayOf(), HttpStatusCode.ServiceUnavailable)
                    } else {
                        val body = when (scenario) {
                            CrlScenario.AuthorityRevoked, CrlScenario.LeafUnavailableAuthorityRevoked -> if (authority) revokedCrl else goodCrl
                            CrlScenario.Stale -> staleCrl
                            CrlScenario.InvalidSignature -> damagedCrl
                            else -> goodCrl
                        }
                        respond(body, HttpStatusCode.OK)
                    }
                })
                try {
                    val crls = ProximityCrlRevocationEvaluator(
                        listOf(certificates.root.encodedDer.toByteArray().encodeToBase64Url()),
                        ProximityCrlScope.ReaderCertificateAndIssuingAuthorities,
                        ProximityCrlFetcher { url, maximumBytes ->
                            val response = client.get(url)
                            if (response.status != HttpStatusCode.OK) ProximityCrlFetchResult.Unavailable
                            else {
                                val bytes = response.body<ByteArray>()
                                assertTrue(bytes.size <= maximumBytes)
                                ProximityCrlFetchResult.Available(bytes.encodeToBase64Url())
                            }
                        },
                    )
                    val configuration = ProximityConfiguration(
                        readerPolicy = ProximityReaderPolicy.RequireTrusted,
                        readerTrustEvaluator = ProximityConfiguredReaderTrustEvaluator(ProximityReaderTrustConfiguration(
                            trustAnchors = listOf(ProximityReaderTrustAnchor(certificates.root.encodedDer.toByteArray().encodeToBase64Url())),
                            revocationPolicy = ProximityReaderRevocationPolicy.Check(crls),
                        )),
                    )
                    val result = wireExchange(fixture, requestWithNames("given_name"), configuration,
                        authenticate = { request, transcript -> authenticateDocument(request, transcript, certificates.readerKey,
                            listOf(certificates.leaf.encodedDer.toByteArray())) })
                    if (scenario == CrlScenario.Unavailable) {
                        val permissive = wireExchange(
                            fixture, requestWithNames("given_name"),
                            configuration.copy(readerPolicy = ProximityReaderPolicy.AllowAnonymousOrUntrusted),
                            authenticate = { request, transcript ->
                                authenticateDocument(request, transcript, certificates.readerKey,
                                    listOf(certificates.leaf.encodedDer.toByteArray()))
                            },
                        )
                        assertEquals(1, permissive.consentCalls)
                        assertEquals(1, permissive.response.documents!!.size)
                    }
                    assertEquals(setOf("https://reader.example/crl", "https://reader.example/ca-crl"), requests.toSet(), scenario.name)
                    assertEquals(0u, result.response.status, scenario.name)
                    if (scenario == CrlScenario.Good) {
                        assertIs<MdocHolderSessionResult.Completed>(result.result)
                        assertEquals(1, result.consentCalls)
                        assertEquals(1, result.response.documents!!.size)
                    } else {
                        val failed = assertIs<MdocHolderSessionResult.Failed>(result.result, scenario.name)
                        if (scenario == CrlScenario.AuthorityRevoked || scenario == CrlScenario.LeafUnavailableAuthorityRevoked) {
                            assertEquals("reader_revoked", failed.error.code, "mDL_SM_mdocRAuth_UF_29")
                        }
                        assertEquals(0, result.consentCalls, scenario.name)
                        assertEquals(null, result.response.documents, scenario.name)
                    }
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `prepared sharing authenticates first then signs only the exact approved credential on reconnect`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val configuration = preparationConfiguration()
            suspend fun context(nonce: Byte): MdocHolderRequestContext {
                val transcript = SessionTranscript.forQr(ByteArray(32) { nonce }, ByteArray(32) { 2 })
                return requestContext(authenticateDocument(requestWithNames("given_name", "family_name"), transcript,
                    certificates.readerKey, listOf(certificates.leaf.encodedDer.toByteArray())), transcript, fixture.readerEphemeralKey)
            }
            val firstProcessor = processor(fixture, configuration)
            val firstContext = context(10)
            val firstPrompt = prompt(firstProcessor.preview(firstContext), 1)
            val firstOwner = owner(fixture, firstProcessor, ProximityApproval.PrepareBeforeSharing)
            assertIs<MdocConsentDecision.Deny>(firstOwner.decide(firstPrompt))
            firstOwner.publish(ProximityState.Completed(1, declined = true))
            val plan = assertIs<ProximityState.PreparationRequired>(firstOwner.state.value).plan
            val review = plan.review
            assertEquals("Verified reader", review.trustedReaderName)
            val selected = review.documents.single().credentialOptions.single { it.credentialId == "mdl-2" }
            val selection = submissionFor(review, selected).let { it.copy(documents = it.documents.map { document ->
                document.copy(disclosedElements = document.disclosedElements.filter { field -> field.elementIdentifier == "given_name" }.toSet())
            }) }
            val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
            assertEquals(null, sharing.claim(fixture.wallet))
            val nextProcessor = processor(fixture, configuration)
            val nextContext = context(11)
            val nextPreview = nextProcessor.preview(nextContext)
            val nextOwner = owner(fixture, nextProcessor, ProximityApproval.Prepared(sharing), canReview = { false })
            assertIs<MdocConsentDecision.Approve>(nextOwner.decide(prompt(nextPreview, 1)))
            assertIs<ProximityState.AuthorizingHolderKey>(nextOwner.state.value)
            val response = decodeResponse(assertIs<MdocResponseResolution.Send>(nextProcessor.resolve(nextContext, nextPreview)))
            val data = response.documents!!.single().issuerSigned.namespaces!!.getValue("org.iso.18013.5.1").entries
            assertEquals(listOf("given_name"), data.map { it.value.elementIdentifier })
            assertEquals("Grace", assertIs<CborString>(data.single().value.elementValue).value)
            nextOwner.sending(1)
            nextOwner.sent(1)
            nextOwner.publish(ProximityState.Completed(1, declined = false))
            val receipt = assertNotNull(assertIs<ProximityState.Completed>(nextOwner.state.value).receipt)
            assertEquals(plan.review, receipt.review)
            assertEquals(ProximityApprovalTiming.BeforeConnection, receipt.approvalTiming)
            assertEquals("mdl-2", receipt.submission.documents.single().credentialId)
            assertEquals("prepared_sharing_used", sharing.claim(fixture.wallet)?.code)
            firstOwner.cancel()
            nextOwner.cancel()
        }
    }

    @Test
    fun `prepared sharing rejects expanded fields retention purpose extensions and another trusted reader`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val otherCertificate = X509CertificateUtil.createSelfSignedCertificate(certificates.readerKey,
                SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)) { subjectDn = "CN=Another trusted reader" }
            val configuration = preparationConfiguration()
            suspend fun context(request: DeviceRequest, otherReader: Boolean = false): MdocHolderRequestContext {
                val certificate = if (otherReader) otherCertificate else certificates.leaf
                val transcript = transcript()
                return requestContext(authenticateDocument(request, transcript, certificates.readerKey,
                    listOf(certificate.encodedDer.toByteArray())), transcript, fixture.readerEphemeralKey)
            }
            val firstProcessor = processor(fixture, configuration)
            val preview = firstProcessor.preview(context(requestWithNames("given_name")))
            val plan = assertNotNull(firstProcessor.sharingPlan(prompt(preview, 1)))
            val selection = submissionFor(plan.review, plan.review.documents.single().credentialOptions.first())
            val retained = DeviceRequest(DeviceRequest.VERSION, listOf(DocRequest.fromValues("org.iso.18013.5.1.mDL",
                mapOf("org.iso.18013.5.1" to listOf("given_name")), true)))
            val purpose = requestWithNames("given_name").copy(version = DeviceRequest.VERSION_WITH_SIGNING,
                deviceRequestInfo = ByteStringWrapper(DeviceRequestInfo(useCases = listOf(
                    UseCase(mandatory = true, purposeHints = mapOf("org.iso.18013.5.1" to 2), documentSets = listOf(listOf(0u))),
                ))))
            val requests = listOf(
                "extra field" to requestWithNames("given_name", "family_name"),
                "retention" to retained,
                "purpose" to purpose,
                "extension" to requestWithNames("given_name").copy(extensions = mapOf("customPurpose" to CborString("different"))),
                "other reader" to requestWithNames("given_name"),
            )
            for ((label, request) in requests) {
                val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
                assertEquals(null, sharing.claim(fixture.wallet))
                val nextProcessor = processor(fixture, configuration)
                val nextPreview = nextProcessor.preview(context(request, label == "other reader"))
                val nextOwner = owner(fixture, nextProcessor, ProximityApproval.Prepared(sharing), canReview = { false })
                assertIs<MdocConsentDecision.Deny>(nextOwner.decide(prompt(nextPreview, 1)), label)
                nextOwner.publish(ProximityState.Completed(1, declined = true))
                assertEquals(ProximityReviewReason.PreparedSharingChanged,
                    assertIs<ProximityState.PreparationRequired>(nextOwner.state.value, label).reason)
                assertEquals("prepared_sharing_used", sharing.claim(fixture.wallet)?.code, label)
                nextOwner.cancel()
            }
            firstProcessor.cancel()
        }
    }

    @Test
    fun `current host interaction state controls preparation even when it changes after session creation`() = runTest {
        withFixture { fixture ->
            val configuration = preparationConfiguration()
            val context = signedWholeRequestContext(fixture)
            for (canReview in listOf(false, true)) {
                val processor = processor(fixture, configuration)
                val prompt = prompt(processor.preview(context), 1)
                var interactionAvailable = !canReview
                val owner = owner(fixture, processor, canReview = { interactionAvailable })
                interactionAvailable = canReview
                if (!canReview) {
                    assertIs<MdocConsentDecision.Deny>(owner.decide(prompt))
                    owner.publish(ProximityState.Completed(1, true))
                    assertIs<ProximityState.PreparationRequired>(owner.state.value)
                } else {
                    val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt) }
                    val review = assertIs<ProximityState.ReviewRequired>(owner.state.value).review
                    assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Decline(review.reviewId)))
                    assertIs<MdocConsentDecision.Deny>(decision.await())
                }
                owner.cancel()
            }
            val anonymous = processor(fixture)
            val anonymousPreview = anonymous.preview(requestContext(fixture.readerEphemeralKey))
            assertEquals(null, anonymous.sharingPlan(prompt(anonymousPreview, 1)))
            val owner = owner(fixture, anonymous, canReview = { false })
            assertIs<MdocConsentDecision.Deny>(owner.decide(prompt(anonymousPreview, 1)))
            owner.publish(ProximityState.Completed(1, true))
            assertEquals("reader_not_eligible_for_preparation", assertIs<ProximityState.Failed>(owner.state.value).error.code)
            owner.cancel()
        }
    }

    @Test
    fun `prepared approval expiration uses monotonic time and expired plans cannot be renewed`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture, preparationConfiguration())
            val preview = processor.preview(signedWholeRequestContext(fixture))
            val verified = assertNotNull(processor.sharingPlan(prompt(preview, 1)))
            val monotonic = TestTimeSource()
            var wallTime = Instant.parse("2026-09-10T12:00:00Z")
            val plan = ProximitySharingPlan(fixture.wallet, verified.review, verified.scope,
                timeSource = monotonic, now = { wallTime })
            val selection = submissionFor(plan.review, plan.review.documents.single().credentialOptions.first())
            val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
            wallTime -= 24.hours
            monotonic += 59.seconds
            assertEquals(1, sharing.remainingSeconds)
            assertEquals(null, sharing.claim(fixture.wallet))
            monotonic += 1.seconds
            assertEquals(0, sharing.remainingSeconds)
            assertEquals(null, sharing.accept(verified.scope, verified.review))
            val expiredBeforeConnection = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
            monotonic += 60.seconds
            assertEquals("prepared_sharing_expired", expiredBeforeConnection.claim(fixture.wallet)?.code)
            monotonic += 8.minutes
            assertTrue(plan.isExpired)
            assertEquals("sharing_plan_expired", assertIs<ProximityPreparationResult.Rejected>(plan.approve(selection)).error.code)
            processor.cancel()
        }
    }

    @Test
    fun `prepared approvals own submitted collections and cannot cross wallets or be claimed twice`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture, preparationConfiguration())
            val preview = processor.preview(signedWholeRequestContext(fixture))
            val plan = assertNotNull(processor.sharingPlan(prompt(preview, 1)))
            val reference = ProximityElementReference("org.iso.18013.5.1", "given_name")
            val fields = mutableSetOf(reference)
            val documents = mutableListOf(ProximityDocumentSubmission(0, "mdl-1", fields))
            val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(ProximitySubmission(documents))).sharing
            fields.clear()
            documents.clear()
            (sharing.submission.documents as MutableList).clear()
            assertEquals(setOf(reference), sharing.submission.documents.single().disclosedElements)
            assertEquals("prepared_sharing_wrong_wallet", sharing.claim(Wallet("another-wallet"))?.code)
            val claims = listOf(async { sharing.claim(fixture.wallet) }, async { sharing.claim(fixture.wallet) }).map { it.await() }
            assertEquals(1, claims.count { it == null })
            assertEquals(listOf("prepared_sharing_used"), claims.mapNotNull { it?.code })
            val choices = listOf(async { sharing.accept(plan.scope, plan.review) }, async { sharing.accept(plan.scope, plan.review) }).map { it.await() }
            assertEquals(1, choices.count { it != null })
            processor.cancel()
        }
    }

    @Test
    fun `cancelled prepared sharing and changed credentials cannot authorize a response`() = runTest {
        withFixture { fixture ->
            val processor = processor(fixture, preparationConfiguration())
            val preview = processor.preview(signedWholeRequestContext(fixture))
            val plan = assertNotNull(processor.sharingPlan(prompt(preview, 1)))
            val selection = submissionFor(plan.review, plan.review.documents.single().credentialOptions.first())
            val beforeClaim = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
            beforeClaim.revoke()
            assertEquals("prepared_sharing_cancelled", beforeClaim.claim(fixture.wallet)?.code)
            val claimed = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
            assertEquals(null, claimed.claim(fixture.wallet))
            claimed.revoke()
            assertEquals(null, claimed.accept(plan.scope, plan.review))
            val changed = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
            assertEquals(null, changed.claim(fixture.wallet))
            val credentialID = selection.documents.single().credentialId
            assertEquals(null, changed.accept(plan.scope.copy(credentials = plan.scope.credentials - credentialID), plan.review))
            assertEquals(null, changed.accept(plan.scope.copy(credentials = plan.scope.credentials +
                (credentialID to ByteString(ByteArray(32) { 9 }))), plan.review))
            assertEquals("prepared_sharing_single_use", assertIs<ProximityPreparationResult.Rejected>(
                plan.approve(selection.copy(continueAfterResponse = true))).error.code)
            processor.cancel()
        }
    }

    @Test
    fun `requested portrait is required before preparation and cannot be hidden by an incomplete credential`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            val transcript = transcript()
            val context = requestContext(authenticateDocument(requestWithNames("given_name", "portrait"), transcript,
                certificates.readerKey, listOf(certificates.leaf.encodedDer.toByteArray())), transcript, fixture.readerEphemeralKey)
            val processor = processor(fixture, preparationConfiguration())
            val plan = assertNotNull(processor.sharingPlan(prompt(processor.preview(context), 1)))
            val portrait = ProximityElementReference("org.iso.18013.5.1", "portrait")
            assertEquals(setOf(portrait), plan.review.documents.single().requiredElements)
            val complete = submissionFor(plan.review, plan.review.documents.single().credentialOptions.first())
            val denied = complete.copy(documents = complete.documents.map { it.copy(disclosedElements = it.disclosedElements - portrait) })
            assertEquals("portrait_required", assertIs<ProximityPreparationResult.Rejected>(plan.approve(denied)).error.code)
            assertIs<ProximityPreparationResult.Prepared>(plan.approve(complete))
            val live = processor(fixture, preparationConfiguration())
            val prompt = prompt(live.preview(context), 1)
            val owner = owner(fixture, live)
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt) }
            val reviewId = assertIs<ProximityState.ReviewRequired>(owner.state.value).review.reviewId
            val rejected = assertIs<ProximityActionResult.Rejected>(owner.dispatch(ProximityAction.Approve(reviewId, denied)))
            assertEquals("portrait_required", rejected.error.code)
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Decline(reviewId)))
            assertIs<MdocConsentDecision.Deny>(decision.await())
            processor.cancel()
        }
    }

    @Test
    fun `same trusted certificate with changed coverage or name requires another decision on either route`() = runTest {
        withFixture { fixture ->
            val context = signedWholeRequestContext(fixture)
            val original = ProximityReaderTrustDecision(
                state = ProximityReaderTrustState.Trusted, certificatePath = ProximityReaderCertificatePathState.Valid,
                revocation = ProximityReaderRevocationState.Good, displayName = "Verified reader",
            )
            var trust = original
            val configuration = ProximityConfiguration(readerTrustEvaluator = ProximityReaderTrustEvaluator { trust })
            val processor = processor(fixture, configuration)
            val plan = assertNotNull(processor.sharingPlan(prompt(processor.preview(context), 1)))
            val selection = submissionFor(plan.review, plan.review.documents.single().credentialOptions.first())
            for (changed in listOf(original.copy(revocation = ProximityReaderRevocationState.NotChecked),
                original.copy(displayName = "Renamed reader"))) {
                trust = changed
                for (interactive in listOf(false, true)) {
                    val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(selection)).sharing
                    assertNull(sharing.claim(fixture.wallet))
                    val next = processor(fixture, configuration)
                    val nextPrompt = prompt(next.preview(context), 1)
                    val owner = owner(fixture, next, ProximityApproval.Prepared(sharing), canReview = { interactive })
                    val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(nextPrompt) }
                    if (interactive) {
                        val pending = assertIs<ProximityState.ReviewRequired>(owner.state.value)
                        assertEquals(ProximityReviewReason.PreparedSharingChanged, pending.reason)
                        owner.dispatch(ProximityAction.Decline(pending.review.reviewId))
                    }
                    assertIs<MdocConsentDecision.Deny>(decision.await())
                    owner.publish(ProximityState.Completed(1, declined = true))
                    if (!interactive) assertEquals(ProximityReviewReason.PreparedSharingChanged,
                        assertIs<ProximityState.PreparationRequired>(owner.state.value).reason)
                }
            }
        }
    }

    @Test
    fun `changed prepared request on an interactive route needs a fresh decision and does not expire that review`() = runTest {
        withFixture { fixture ->
            val certificates = ReaderCertificateProfileFixture.create(fixture.runtime)
            suspend fun context(vararg names: String): MdocHolderRequestContext {
                val transcript = transcript()
                return requestContext(authenticateDocument(requestWithNames(*names), transcript, certificates.readerKey,
                    listOf(certificates.leaf.encodedDer.toByteArray())), transcript, fixture.readerEphemeralKey)
            }
            val processor = processor(fixture, preparationConfiguration())
            val plan = assertNotNull(processor.sharingPlan(prompt(processor.preview(context("given_name")), 1)))
            val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(
                submissionFor(plan.review, plan.review.documents.single().credentialOptions.first()))).sharing
            assertNull(sharing.claim(fixture.wallet))
            val nextProcessor = processor(fixture, preparationConfiguration())
            val prompt = prompt(nextProcessor.preview(context("given_name", "family_name")), 1)
            val owner = owner(fixture, nextProcessor, ProximityApproval.Prepared(sharing), canReview = { true })
            val decision = async(start = CoroutineStart.UNDISPATCHED) { owner.decide(prompt) }
            val state = assertIs<ProximityState.ReviewRequired>(owner.state.value)
            assertEquals(ProximityReviewReason.PreparedSharingChanged, state.reason)
            assertFalse(decision.isCompleted)
            assertFalse(owner.invalidatePrepared(approvalError("prepared_sharing_expired", "Expired")))
            assertEquals(ProximityActionResult.Accepted, owner.dispatch(ProximityAction.Decline(state.review.reviewId)))
            assertIs<MdocConsentDecision.Deny>(decision.await())
            owner.cancel()
            processor.cancel()
        }
    }

    private fun preparationConfiguration() = ProximityConfiguration(
        readerTrustEvaluator = ProximityReaderTrustEvaluator {
            ProximityReaderTrustDecision(state = ProximityReaderTrustState.Trusted,
                certificatePath = ProximityReaderCertificatePathState.Valid, displayName = "Verified reader")
        },
    )

    private enum class CrlScenario { Good, AuthorityRevoked, Unavailable, Stale, InvalidSignature, LeafUnavailableAuthorityRevoked }

    private suspend fun authenticateDocument(
        request: DeviceRequest,
        transcript: SessionTranscript,
        key: Key,
        chain: List<ByteArray>,
    ): DeviceRequest {
        val doc = request.docRequests.single()
        val auth = CoseSign1.createAndSignDetached(
            protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
            unprotectedHeaders = CoseHeaders(x5chain = chain.map(::CoseCertificate)),
            detachedPayload = ReaderAuthenticationPayloads.forDocument(transcript, doc.itemsRequest),
            key = key,
        )
        return request.copy(docRequests = listOf(doc.copy(readerAuth = auth)))
    }

    private data class WireOutcome(
        val result: MdocHolderSessionResult,
        val response: DeviceResponse,
        val consentCalls: Int,
        val unsatisfiedRequest: ProximityUnsatisfiedRequest?,
        val priorResponses: List<DeviceResponse> = emptyList(),
    )

    internal suspend fun sentHistory() = withFixture { fixture ->
        wireExchange(fixture, requestWithNames("given_name"))
        fixture.observed
    }

    private suspend fun wireExchange(
        fixture: Fixture,
        request: DeviceRequest,
        configuration: ProximityConfiguration = ProximityConfiguration(),
        denyFamilyName: Boolean = false,
        followupRequest: DeviceRequest? = null,
        authenticate: suspend (DeviceRequest, SessionTranscript) -> DeviceRequest = { value, _ -> value },
    ): WireOutcome = withContext(Dispatchers.Default) {
        // Ktor and platform crypto use real dispatchers; virtual time must not expire their session.
        suspend fun key(id: String) = fixture.runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.KEY_AGREEMENT),
        ))
        val deviceKey = key("wire-holder-ephemeral")
        val readerKey = key("wire-reader-ephemeral")
        val method = DeviceRetrievalMethod.Nfc(1024u, 1024u)
        val context = EngagementContext(MdocProximityProfile.ISO_18013_5_ED2_DIS_2026, 1_048_576, MdocEngagementMode.Qr)
        val capabilities = MdocSessionCapabilities.forSession(context.profile, deviceKey, emptySet())
        val engagement = MdocDeviceEngagementFactory().create(deviceKey, listOf(method), context, capabilities)
        val readerPublic = (readerKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey()
        val readerBytes = coseCompliantCbor.encodeToByteArray(readerPublic)
        val transcript = SessionTranscript.forQr(engagement.engagement.encodedCopy(), readerBytes)
        val cipher = MdocSessionCipher.establishForReader(readerKey, engagement.engagement.value.security.eDeviceKey.value,
            MdocCryptoHelper.buildSessionTranscriptBytes(transcript))
        val processor = processor(fixture, configuration)
        val loopback = FakeProximityLoopback.create()
        var consentCalls = 0
        val engine = MdocHolderProtocolEngine(deviceKey, listOf(QrMdocEngagementSource(listOf(FakeTransportProvider(method, loopback.holder)))), processor,
            MdocConsentHandler { prompt ->
                consentCalls++
                val review = processor.review(prompt)
                val option = review.documents.single().credentialOptions.first()
                val all = submissionFor(review, option).copy(continueAfterResponse = followupRequest != null)
                val submission = if (!denyFamilyName) all else all.copy(documents = all.documents.map { document ->
                    document.copy(disclosedElements = document.disclosedElements.filterNot { it.elementIdentifier == "family_name" }.toSet())
                })
                assertEquals(null, processor.accept(prompt, review.reviewId, submission))
                MdocConsentDecision.Approve(prompt.bindingToken)
            }, context, capabilities)
        try {
            loopback.reader.send(ByteString(coseCompliantCbor.encodeToByteArray(SessionEstablishment(
                ByteStringWrapper(readerPublic, readerBytes), cipher.encrypt(coseCompliantCbor.encodeToByteArray(authenticate(request, transcript))),
            ))))
            followupRequest?.let { next ->
                loopback.reader.send(ByteString(coseCompliantCbor.encodeToByteArray(SessionData(
                    data = cipher.encrypt(coseCompliantCbor.encodeToByteArray(next)),
                ))))
            }
            val result = engine.run()
            val messages = mutableListOf<SessionData>()
            while (true) messages += coseCompliantCbor.decodeFromByteArray<SessionData>((loopback.reader.receive() ?: break).toByteArray())
            assertEquals(20u, messages.lastOrNull()?.status, "Session result: $result")
            val responses = messages.mapNotNull { it.data }.map {
                coseCompliantCbor.decodeFromByteArray<DeviceResponse>(cipher.decrypt(it))
            }
            WireOutcome(result, responses.last(), consentCalls,
                (result as? MdocHolderSessionResult.NoData)?.let { processor.takeUnsatisfiedRequest(it.exchange) }, responses.dropLast(1))
        } finally {
            cipher.close()
            processor.cancel()
        }
    }

    private fun processor(fixture: Fixture, configuration: ProximityConfiguration = ProximityConfiguration()) =
        ProximityRequestProcessor(fixture.wallet, configuration, setOf(Cose.Algorithm.ES256))

    private suspend fun owner(
        fixture: Fixture,
        processor: ProximityRequestProcessor,
        approval: ProximityApproval = ProximityApproval.AskEachTime,
        canReview: () -> Boolean = { true },
    ): ProximitySessionOwner =
        ProximitySessionOwner(
            ProximityState.CheckingPrerequisites(ProximityCoordinator(fixture.wallet, null).capabilities(ProximityConfiguration())),
            Channel(Channel.CONFLATED), approval, canReview,
        ).also { it.attach(processor) }

    private fun prompt(preview: MdocRequestPreview, exchange: Int) =
        MdocConsentPrompt(ByteString(ByteArray(32) { exchange.toByte() }), exchange, preview)

    private fun decodeResponse(response: MdocResponseResolution.Send): DeviceResponse =
        coseCompliantCbor.decodeFromByteArray(response.exactResponse.toByteArray())

    private fun requestWithNames(vararg names: String) = DeviceRequest(
        version = DeviceRequest.VERSION,
        docRequests = listOf(DocRequest.fromValues("org.iso.18013.5.1.mDL", mapOf("org.iso.18013.5.1" to names.toList()), false)),
    )

    private suspend fun fixture(
        holderSpec: KeySpec = KeySpec.Edwards(EdwardsCurve.ED25519),
        holderUsages: Set<KeyUsage> = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        holderTransform: (Key) -> Key = { it },
        docType: String = "org.iso.18013.5.1.mDL",
        customizeCertificate: X509CertificateDataBuilder.() -> Unit = {},
        status: Status? = null,
    ): Fixture {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val holderKey = holderTransform(runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("proximity-holder-key"),
                spec = holderSpec,
                usages = holderUsages,
            )
        ))
        val issuerKey = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("proximity-issuer-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val rootKey = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("proximity-root-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val readerKey = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("proximity-reader-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.KEY_AGREEMENT),
            )
        )
        val certificateAlgorithm =
            SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
        val rootCertificate = X509CertificateUtil.createSelfSignedCertificate(rootKey, certificateAlgorithm) {
            subjectDn = "CN=Proximity wallet test root"
        }
        val documentSignerCertificate = X509CertificateUtil.createCertificate(
            issuerKey = rootKey,
            issuerCert = rootCertificate,
            signatureAlgorithm = certificateAlgorithm,
        ) {
            profileDocumentSignerCertificate(
                crlDistributionPointUri = "https://issuer.example/crl",
                issuerUri = "https://issuer.example",
                subjectKey = issuerKey,
                subjectDnCountryCode = "AT",
                subjectDnOrganizationName = "walt.id test",
                subjectDnCommonName = "Proximity wallet test issuer",
            )
            customizeCertificate()
        }
        val keyStore = InMemoryKeyStore().also { it.addCrypto2Key(holderKey) }
        val credentialStore = InMemoryCredentialStore()
        val observed = mutableListOf<WalletHistoryEvent>()
        val wallet = Wallet(
            id = "proximity-request-processor",
            history = object : WalletHistoryStore {
                override suspend fun record(event: WalletHistoryEvent) { observed += event }
                override suspend fun get(id: String) = error("Unexpected history read")
                override suspend fun update(id: String, change: (HistoryEntry) -> WalletHistoryEvent?) =
                    error("Unexpected history update")
                override suspend fun purge(id: String) = error("Unexpected history purge")
                override suspend fun page(type: String?, cursor: String?, limit: Int) = error("Unexpected history page read")
            },
            keyStores = listOf(keyStore),
            credentialStores = listOf(credentialStore),
        )
        listOf("mdl-1", "mdl-2").forEach { credentialId ->
            wallet.addCredential(
                wallet.withImportedHolderKeyBinding(
                    issueCredential(credentialId, holderKey, issuerKey, documentSignerCertificate, docType, status)
                )
            )
        }
        val readerPublic = assertIs<EncodedKey.Jwk>(
            assertNotNull(readerKey.capabilities.publicKeyExporter).exportPublicKey()
        ).toCoseKey()
        return Fixture(
            observed = observed,
            wallet = wallet,
            runtime = runtime,
            readerEphemeralKey = ExactCbor.of(
                readerPublic,
                coseCompliantCbor.encodeToByteArray(CoseKey.serializer(), readerPublic),
            ),
        )
    }

    private suspend fun <T> withFixture(
        holderSpec: KeySpec = KeySpec.Edwards(EdwardsCurve.ED25519),
        holderUsages: Set<KeyUsage> = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        holderTransform: (Key) -> Key = { it },
        docType: String = "org.iso.18013.5.1.mDL",
        customizeCertificate: X509CertificateDataBuilder.() -> Unit = {},
        block: suspend (Fixture) -> T,
    ): T {
        val fixture = fixture(holderSpec, holderUsages, holderTransform, docType, customizeCertificate)
        return try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    private suspend fun issueCredential(
        id: String,
        holderKey: Key,
        issuerKey: Key,
        documentSignerCertificate: X509Certificate,
        docType: String,
        status: Status?,
    ): StoredCredential {
        val holderPublicJwk = assertIs<EncodedKey.Jwk>(
            assertNotNull(holderKey.capabilities.publicKeyExporter).exportPublicKey()
        )
        val issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = issuerKey,
            signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = listOf(CoseCertificate(documentSignerCertificate.encodedDer.toByteArray())),
            holderKey = holderPublicJwk.toCoseKey(),
            docType = docType,
            keyAuthorizations = KeyAuthorization(namespaces = listOf("org.example.application")),
            status = status,
            data = MdocIssuer.MdocUniversalIssuanceData(
                namespaces = mapOf(
                    "org.iso.18013.5.1" to JsonObject(
                        mapOf(
                            "given_name" to JsonPrimitive(if (id == "mdl-1") "Ada" else "Grace"),
                            "family_name" to JsonPrimitive(if (id == "mdl-1") "Lovelace" else "Hopper"),
                            "portrait" to JsonPrimitive("AQID"),
                        )
                    ),
                    DOMESTIC_NAMESPACE to JsonObject(
                        mapOf(
                            DOMESTIC_ELEMENTS[0] to JsonPrimitive("AT-9-001"),
                            DOMESTIC_ELEMENTS[1] to JsonPrimitive("resident"),
                        )
                    ),
                )
            ),
        )
        val raw = coseCompliantCbor.encodeToByteArray(
            Document.serializer(),
            Document(docType = docType, issuerSigned = issuerSigned),
        ).encodeToBase64Url()
        return StoredCredential(
            id = id,
            credential = CredentialParser.detectAndParse(raw).second,
            label = id,
        )
    }

    private fun requestContext(
        readerEphemeralKey: ExactCbor<CoseKey>,
    ): MdocHolderRequestContext {
        val request = unsignedRequest()
        val transcript = transcript()
        return requestContext(request, transcript, readerEphemeralKey)
    }

    private suspend fun signedWholeRequestContext(fixture: Fixture): MdocHolderRequestContext {
        val transcript = transcript()
        val unsigned = unsignedRequest()
        val key = fixture.runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("proximity-reader-authentication-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val certificate = X509CertificateUtil.createSelfSignedCertificate(
            key,
            SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER),
        ) { subjectDn = "CN=Proximity reader authentication test" }
        val authentication = CoseSign1.createAndSignDetached(
            protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
            unprotectedHeaders = CoseHeaders(
                x5chain = listOf(CoseCertificate(certificate.encodedDer.toByteArray()))
            ),
            detachedPayload = ReaderAuthenticationPayloads.forAllDocuments(
                transcript,
                unsigned.docRequests.map { it.itemsRequest },
                unsigned.deviceRequestInfo,
            ),
            key = key,
        )
        val signed = unsigned.copy(
            version = DeviceRequest.VERSION_WITH_SIGNING,
            readerAuthAll = listOf(authentication, authentication),
        )
        return requestContext(signed, transcript, fixture.readerEphemeralKey)
    }

    private fun unsignedRequest(): DeviceRequest = DeviceRequest(
            version = DeviceRequest.VERSION,
            docRequests = listOf(
                DocRequest.fromValues(
                    docType = "org.iso.18013.5.1.mDL",
                    requestedElements = mapOf("org.iso.18013.5.1" to listOf("given_name")),
                    intentToRetain = false,
                )
            ),
        )

    private fun transcript(): SessionTranscript =
        SessionTranscript.forQr(ByteArray(32) { 1 }, ByteArray(32) { 2 })

    private fun requestContext(
        request: DeviceRequest,
        transcript: SessionTranscript,
        readerEphemeralKey: ExactCbor<CoseKey>,
        exchange: Int = 1,
    ): MdocHolderRequestContext = MdocHolderRequestContext(
            request = ExactCbor.of(
                request,
                coseCompliantCbor.encodeToByteArray(DeviceRequest.serializer(), request),
            ),
            transcript = ExactCbor.of(
                transcript,
                MdocCryptoHelper.buildSessionTranscriptBytes(transcript),
            ),
            readerEphemeralKey = readerEphemeralKey,
            exchange = exchange,
        )

    private fun submissionFor(
        review: ProximityReview,
        option: ProximityCredentialOption,
    ): ProximitySubmission = ProximitySubmission(
        documents = listOf(
            ProximityDocumentSubmission(
                requestIndex = review.documents.single().requestIndex,
                credentialId = option.credentialId,
                disclosedElements = option.requestedElements.mapTo(linkedSetOf()) {
                    ProximityElementReference(it.namespace, it.elementIdentifier)
                },
            )
        )
    )

    private class RecordingProfile(
        private val compatibleCredentialId: String,
    ) : ProximityApplicationProfile {
        override val id: String = "test-profile"
        var input: ProximityApplicationProfileInput? = null

        override suspend fun evaluate(
            input: ProximityApplicationProfileInput,
        ): ProximityApplicationProfileResult {
            this.input = input
            return ProximityApplicationProfileResult.Recognized(
                ProximityApplicationAuthorization(
                    profileId = id,
                    displayTitle = "Test authorization",
                    details = listOf(
                        ProximityApplicationAuthorizationDetail(
                            id = "amount",
                            label = "Amount",
                            value = "EUR 1.00",
                        )
                    ),
                    compatibleCredentialIds = setOf(compatibleCredentialId),
                    resultBindingDigestBase64Url = Base64.UrlSafe
                        .withPadding(Base64.PaddingOption.ABSENT)
                        .encode(ByteArray(32) { 3 }),
                )
            )
        }
    }

    private class TestProfile(
        override val id: String,
        private val evaluate: suspend () -> ProximityApplicationProfileResult,
    ) : ProximityApplicationProfile {
        override suspend fun evaluate(
            input: ProximityApplicationProfileInput,
        ): ProximityApplicationProfileResult = evaluate()
    }

    private class FailingCredentialStore(
        private val failure: HolderKeyBindingException,
    ) : WalletCredentialStore {
        override suspend fun getCredential(id: String): StoredCredential? = null

        override suspend fun listCredentials(): Flow<StoredCredential> = flow { throw failure }

        override suspend fun addCredential(entry: StoredCredential) = error("Not supported in this test")

        override suspend fun removeCredential(id: String): Boolean = false
    }

    private fun profileAuthorization(profileId: String): ProximityApplicationAuthorization =
        ProximityApplicationAuthorization(
            profileId = profileId,
            displayTitle = "Test authorization",
            details = listOf(
                ProximityApplicationAuthorizationDetail("amount", "Amount", "EUR 1.00")
            ),
            compatibleCredentialIds = setOf("mdl-1"),
            resultBindingDigestBase64Url = Base64.UrlSafe
                .withPadding(Base64.PaddingOption.ABSENT)
                .encode(ByteArray(32) { 4 }),
        )

    private companion object {
        const val DOMESTIC_NAMESPACE = "org.iso.18013.5.1.AT"
        val DOMESTIC_ELEMENTS = listOf("domestic_admin_code", "domestic_resident_status")
    }

    private class Fixture(
        val observed: MutableList<WalletHistoryEvent>,
        val wallet: Wallet,
        val runtime: CryptoRuntime,
        val readerEphemeralKey: ExactCbor<CoseKey>,
    ) {
        suspend fun close() = runtime.close()
    }
}
