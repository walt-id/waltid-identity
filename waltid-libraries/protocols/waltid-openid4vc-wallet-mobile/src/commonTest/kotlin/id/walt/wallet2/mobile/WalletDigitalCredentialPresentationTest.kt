@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import io.ktor.http.URLBuilder
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.cose.verifyDetached
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.waltid.openid4vp.wallet.presentation.MdocPresenter
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.MdocsExamples
import id.walt.credentials.examples.SdJwtExamples
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.base64Url
import id.walt.crypto.utils.Base64Utils.decodeFromBase64
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EdwardsCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.mso.KeyAuthorization
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.Signer
import id.walt.wallet2.consent.PaymentConsentException
import id.walt.wallet2.mobile.presentation.NativeScaPresentationAuthorizer
import kotlinx.coroutines.CancellationException
import id.walt.mdoc.objects.document.Document
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.RegistrationCertificateTrust
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.registration.RegistrationCertificate
import id.walt.registration.registrationFixture
import id.walt.sdjwt.Crypto2AsyncJWTCryptoProvider
import id.walt.sdjwt.Crypto2SdJwtKey
import id.walt.sdjwt.SDField
import id.walt.sdjwt.SDJwt
import id.walt.sdjwt.SDMap
import id.walt.sdjwt.SDPayload
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.wallet2.data.HolderKeyBindingErrorCode
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet as CoreWallet
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.withImportedHolderKeyBinding
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntry
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialReview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialReaderAuthentication
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.digitalcredentials.StaleRegistryEntryException
import id.walt.wallet2.mobile.digitalcredentials.UnavailableCredentialRegistry
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationDisclosureSelection
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.mobile.presentation.PresentationTransactionData
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenSubject
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Presentation over the OS-mediated Digital Credentials API, driven through the [Wallet] facade
 * rather than the protocol module, which owns two translations no protocol-level test can reach:
 * platform registry entry ids become wallet credential ids, and configured transaction-data profiles
 * become the metadata the provider consent UI renders.
 */
class WalletDigitalCredentialPresentationTest {

    @Test
    fun credentialOnlyPreviewsNeverWaitForTheOptionalProfileSource() = runTest {
        var loads = 0
        val source = CompletableDeferred<List<TransactionDataProfile>>()
        val fixture = walletFixture(sdJwtCredential(), transactionDataProfilesLoader = { loads++; source.await() })
        val dc = fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(data = sdJwtQuery()))
        assertEquals(1, dc.credentialOptions.size)
        val data = Json.parseToJsonElement(sdJwtQuery()).jsonObject
        val url = URLBuilder("openid4vp://authorize").apply {
            data.forEach { (name, value) ->
                if (name !in setOf("client_id", "response_mode")) parameters.append(name,
                    if (value is JsonPrimitive) value.content else value.toString())
            }
            parameters.append("client_id", "redirect_uri:https://verifier.example/response")
            parameters.append("response_mode", "direct_post")
            parameters.append("response_uri", "https://verifier.example/response")
        }.buildString()
        assertTrue(fixture.wallet.previewPresentation(url) is PresentationPreviewResult.Ready)
        assertEquals(0, loads)
        assertFalse(source.isCompleted)
    }

    @Test
    fun aFailedProfileLoadCanBeRetriedOnTheSameWallet() = runTest {
        var loads = 0
        val fixture = walletFixture(sdJwtCredential(), transactionDataProfilesLoader = {
            if (++loads == 1) error("Temporary profile service outage")
            listOf(TransactionDataProfile(PAYMENT_TYPE, """{"type":"object","required":["amount","currency"]}""", "Payment Authorization"))
        })
        val request = dcApiRequest(data = sdJwtQuery(transactionData = listOf(paymentTransactionData())))
        assertFailsWith<IllegalStateException> { fixture.wallet.previewDigitalCredentialPresentation(request) }
        val preview = fixture.wallet.previewDigitalCredentialPresentation(request)
        assertEquals(PAYMENT_TYPE, preview.request.transactionData.single().type)
        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            preview.requestId, PresentationSelection(preview.credentialOptions.map { it.selection }),
        )
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)
        assertNotNull(Json.parseToJsonElement(response.dataJson).jsonObject["vp_token"])
        fixture.wallet.previewDigitalCredentialPresentation(request)
        assertEquals(2, loads)
    }

    @Test
    fun signedRegistrationAllowsPresentationAndRejectsOverAskingBeforeMatching() = runTest {
        val registration = registrationFixture()
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier2" to ClientMetadata(jwks = ClientMetadata.Jwks(
                listOf(jwkWithKid(verifierKey.getPublicKey().exportJWKObject(), verifierKey.getKeyId()))))),
            registrationCertificates = RegistrationCertificateTrust(InMemoryTrustStore(listOf(registration.root)),
                subjects = mapOf("verifier2" to "registered-party")),
        )
        val query = Json.parseToJsonElement(sdJwtQuery()).jsonObject
        val credential = query.getValue("dcql_query").jsonObject.getValue("credentials").jsonArray.single().jsonObject
        val allowed = JsonObject(credential.filterKeys { it == "format" || it == "meta" } + ("claim" to credential.getValue("claims")))
        val token = RegistrationCertificate.generate(JsonObject(registration.claims + ("credentials" to JsonArray(listOf(allowed)))),
            registration.key, listOf(registration.leaf.encodedDer.toByteArray().encodeToBase64()))
        val payload = JsonObject(query + ("verifier_info" to JsonArray(listOf(buildJsonObject {
            put("format", "registration_cert"); put("data", token)
        }))))
        val fixture = walletFixture(sdJwtCredential(), sdJwtCredential("pid-2"), clientIdTrustConfiguration = trust)
        val registryId = fixture.registryEntryId("pid-1")
        val preview = fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(
            protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
            data = signedRequestObject(verifierKey, payload), selectedRegistryEntryIds = listOf(registryId),
        ))
        val review = fixture.wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(preview.credentialOptions.selections()))
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)
        assertEquals(DigitalCredentialProtocols.OPENID4VP_SIGNED, response.protocol)

        fixture.forgetCredentialReads()
        assertFailsWith<StaleRegistryEntryException> {
            fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(data = sdJwtQuery(), selectedRegistryEntryIds = listOf("stale-entry")))
        }
        fixture.forgetCredentialReads()
        val overAsking = Json.parseToJsonElement(payload.toString().replace("family_name", "given_name")).jsonObject
        val error = assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(
                protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                data = signedRequestObject(verifierKey, overAsking),
            ))
        }
        assertTrue(error.message.orEmpty().contains("registered credential permissions"))
        assertTrue(fixture.credentialReads().isEmpty())

        fixture.forgetCredentialReads()
        val selectedError = assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(
                protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                data = signedRequestObject(verifierKey, overAsking), selectedRegistryEntryIds = listOf(registryId),
            ))
        }
        assertTrue(selectedError.message.orEmpty().contains("registered credential permissions"))
        assertEquals(setOf("pid-1"), fixture.credentialReads().toSet())
    }

    @Test
    fun presentationSelectionCapturesCallerListsAndPreservesExplicitEmptyDisclosures() {
        val credential = PresentationCredentialSelection("query", "credential")
        val credentials = mutableListOf(credential)
        val disclosures = mutableListOf<PresentationDisclosureSelection>()
        val selection = PresentationSelection(credentials, disclosures)
        credentials.clear()
        disclosures.add(PresentationDisclosureSelection("query", "credential", "name"))
        assertEquals(listOf(credential), selection.credentials)
        assertEquals(emptyList(), selection.disclosures)
        assertEquals(null, PresentationSelection(listOf(credential)).disclosures)
    }

    @Test
    fun reviewedSubmissionOwnsSelectionsBeforeItsFirstSuspendedRead() = runTest {
        val fixture = walletFixture(sdJwtCredential())
        try {
            val preview = fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(data = sdJwtQuery()))
            val option = preview.credentialOptions.single()
            val selections = preview.credentialOptions.selections().toMutableList()
            val disclosures = option.disclosures.filter { it.selectivelyDisclosable }.map {
                PresentationDisclosureSelection(option.queryId, option.credential.id, it.path)
            }.toMutableList()
            assertTrue(disclosures.isNotEmpty())
            val review = fixture.wallet.reviewDigitalCredentialPresentation(
                preview.requestId, PresentationSelection(credentials = selections, disclosures = disclosures),
            )
            val reading = CompletableDeferred<Unit>()
            val resumeReading = CompletableDeferred<Unit>()
            fixture.beforeNextCredentialRead {
                reading.complete(Unit)
                resumeReading.await()
            }
            val submitted = async { fixture.wallet.submitDigitalCredentialPresentation(review) }
            try {
                reading.await()
                selections.clear()
                disclosures.clear()
            } finally { resumeReading.complete(Unit) }
            val data = Json.parseToJsonElement(submitted.await().dataJson).jsonObject
            val presented = SDJwt.parse(fixture.presentationFor("pid", data))
            assertTrue(presented.fullPayload.containsKey("family_name"))
        } finally { fixture.wallet.close() }
    }

    @Test
    fun previewsAndSubmitsAnSdJwtVcRequestThroughTheDigitalCredentialsApi() = runTest {
        val fixture = walletFixture(sdJwtCredential())

        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                data = sdJwtQuery(),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
            )
        )

        val cardData = Json.parseToJsonElement(preview.credentialOptions.single().credential.typeMetadataJson).jsonObject
        assertEquals(setOf("vct"), cardData.keys)
        assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, preview.protocol)
        assertEquals("https://verifier.example", preview.verifiedOrigin)
        // The unsigned protocol ignores the request-supplied client_id; the platform origin is the
        // only authenticated requester identity.
        assertEquals(null, preview.request.clientId)
        assertEquals("dc_api", preview.request.responseMode)
        assertEquals("dc+sd-jwt", preview.credentialOptions.single().credential.format)
        assertEquals("pid-1", preview.credentialOptions.single().credential.id)
        assertEquals(DigitalCredentialReaderAuthentication.NotApplicable, preview.readerAuthentication)

        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(credentials = preview.credentialOptions.selections()),
        )
        assertFalse(review.claims.credentials.single().wholeCredential)
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)

        assertTrue(review.requiresAppReview, "The SD-JWT includes additional cleartext")
        assertNull(review.claims.idTokenSubject)
        assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, response.protocol)
        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        // response_mode=dc_api returns the members in cleartext for the platform to relay.
        assertEquals(setOf("vp_token"), data.keys)
        // An SD-JWT VC presentation ends in the KB-JWT that proves the holder answered this request
        // rather than replaying an earlier presentation.
        val presentation = fixture.presentationFor("pid", data)
        assertEquals(3, presentation.substringAfterLast('~').split('.').size, "missing KB-JWT: $presentation")
        assertEquals(SDJwt.parse(presentation).fullPayload, Json.parseToJsonElement(review.claims.credentials.single().claimsJson))
        assertTrue(review.claims.credentials.single().locations.isNotEmpty())
    }

    @Test
    fun aPathOnlyPickerSelectionStillRequiresReviewOfSimpleMdocValues() = runTest {
        val key = signingKey("path-only-holder")
        val fixture = walletFixtureWithKeys(
            keys = listOf(key),
            credentials = arrayOf(mdocCredential(holderKey = key)),
            registrationProjection = RegistryProjection.Android(includeClaimValues = false, fetchRemoteArtwork = false),
        )
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(data = mdocQuery(), selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1"))),
        )
        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(credentials = preview.credentialOptions.selections()),
        )
        assertTrue(review.requiresAppReview)
    }

    @Test
    fun previewsAndSubmitsAnMdocRequestThroughTheDigitalCredentialsApi() = runTest {
        val holderKey = signingKey("mdoc-holder-key")
        val unrelatedDefaultKey = signingKey("unrelated-wallet-default")
        val fixture = walletFixtureWithKeys(
            keys = listOf(unrelatedDefaultKey, holderKey),
            credentials = arrayOf(mdocCredential(holderKey = holderKey)),
        )

        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                data = mdocQuery(),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1")),
            )
        )

        val option = preview.credentialOptions.single()
        assertEquals("mso_mdoc", option.credential.format)
        assertEquals("mdl-1", option.credential.id)
        assertEquals("Inga", option.disclosures.single().displayValue)
        assertEquals(listOf(listOf("mdl")), preview.credentialRequirements.single().options)

        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(credentials = preview.credentialOptions.selections()),
        )
        assertFalse(review.claims.credentials.single().wholeCredential)
        assertFalse(review.requiresAppReview, "A matching picker selection covers the one requested mdoc field")
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)

        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        assertEquals(setOf("vp_token"), data.keys)
        val document = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(
            fixture.presentationFor("mdl", data).decodeFromBase64Url()).documents!!.single()
        val expected = buildJsonObject { put(MDOC_NAMESPACE, buildJsonObject { put("given_name", "Inga") }) }
        assertEquals(expected, document.issuerSigned.namespacesToJson())
        val contribution = review.claims.credentials.single()
        assertEquals(expected, Json.parseToJsonElement(contribution.claimsJson))
        val diagnostic = contribution.toString()
        assertFalse("Inga" in diagnostic)
        assertFalse("given_name" in diagnostic)
        assertFalse(contribution.credentialId in diagnostic)
    }

    @Test
    fun reviewPreservesWhetherTheVerifierIntendsToKeepAnMdocElement() = runTest {
        val holder = signingKey("retention-holder")
        val fixture = walletFixtureWithKeys(listOf(holder), arrayOf(mdocCredential(holderKey = holder)))
        try {
            suspend fun location(intent: Boolean?) = mdocQuery().let { query ->
                val data = if (intent == null) query else query.replace("\"path\"", "\"intent_to_retain\":$intent,\"path\"")
                val preview = fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(data = data))
                val review = fixture.wallet.reviewDigitalCredentialPresentation(
                    preview.requestId, PresentationSelection(preview.credentialOptions.selections()),
                )
                review.claims.credentials.single().locations.single { it.sourcePathJson == """["$MDOC_NAMESPACE","given_name"]""" }
            }
            assertEquals(true, location(true).intentToRetain)
            assertEquals(false, location(false).intentToRetain)
            assertNull(location(null).intentToRetain)
        } finally {
            fixture.wallet.close()
        }
    }

    @Test
    fun pickerOnlyRequiresTheCompleteDisplayedValueAndNoRetentionOrChoiceAmbiguity() = runTest {
        val holder = signingKey("picker-holder")
        suspend fun reviewNeeded(value: String, query: String = mdocQuery()): Boolean {
            val fixture = walletFixtureWithKeys(listOf(holder), arrayOf(mdocCredential(holderKey = holder, givenName = value)))
            try {
                val preview = fixture.wallet.previewDigitalCredentialPresentation(
                    dcApiRequest(data = query, selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1"))),
                )
                return fixture.wallet.reviewDigitalCredentialPresentation(
                    preview.requestId, PresentationSelection(preview.credentialOptions.selections()),
                ).requiresAppReview
            } finally {
                fixture.wallet.close()
            }
        }
        assertFalse(reviewNeeded("x".repeat(128)))
        assertTrue(reviewNeeded("x".repeat(129)))
        assertTrue(reviewNeeded("data:text/plain,Ada"))
        assertTrue(reviewNeeded("Ada", mdocQuery().replace("\"path\"", "\"intent_to_retain\":true,\"path\"")))
        assertTrue(reviewNeeded("Ada", mdocQuery().replace("\"claims\"", "\"multiple\":true,\"claims\"")))
    }

    @Test
    fun distinctMdocNamesWithTheSamePickerLabelNeedAppReview() = runTest {
        val holder = signingKey("picker-labels")
        val fixture = walletFixtureWithKeys(
            listOf(holder), arrayOf(mdocCredential(holderKey = holder, additionalName = "given-name")),
            registrationProjection = RegistryProjection.Android(true, false) { it.replace('-', '_') },
        )
        try {
            val query = mdocQuery().replace(
                """"given_name"]}""",
                """"given_name"]},{"path":["$MDOC_NAMESPACE","given-name"]}""",
            )
            val preview = fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(data = query, selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1"))),
            )
            val review = fixture.wallet.reviewDigitalCredentialPresentation(
                preview.requestId, PresentationSelection(preview.credentialOptions.selections()),
            )
            assertTrue(review.requiresAppReview)
        } finally {
            fixture.wallet.close()
        }
    }

    @Test
    fun changingTheSelectedCardRequiresAppReviewAndInvalidatesAnEarlierDecision() = runTest {
        val holder = signingKey("mdoc-holder")
        val fixture = walletFixtureWithKeys(listOf(holder), arrayOf(mdocCredential(holderKey = holder)))
        val entry = fixture.registryEntryId("mdl-1")
        suspend fun review() = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(data = mdocQuery(), selectedRegistryEntryIds = listOf(entry)),
        ).let { preview ->
            fixture.wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(preview.credentialOptions.selections()))
        }

        val first = review()
        assertFalse(first.requiresAppReview)
        fixture.replaceCard(mdocCredential(holderKey = holder, givenName = "Ada"))
        assertFailsWith<PresentationReviewChangedException> { fixture.wallet.submitDigitalCredentialPresentation(first) }

        // The old picker entry still identifies this card, but it cannot authorize its new contents.
        val replacement = review()
        assertTrue(replacement.requiresAppReview)
        val shown = Json.parseToJsonElement(replacement.claims.credentials.single().claimsJson).jsonObject
        assertEquals("Ada", shown.getValue(MDOC_NAMESPACE).jsonObject.getValue("given_name").jsonPrimitive.content)
        fixture.wallet.submitDigitalCredentialPresentation(replacement)
    }

    @Test
    fun aCombinedRequestRequiresAppReviewAndReturnsTheReviewedIdentityForTheOrigin() = runTest {
        val holder = signingKey("mdoc-holder")
        val fixture = walletFixtureWithKeys(listOf(holder), arrayOf(mdocCredential(holderKey = holder)))
        val data = buildJsonObject {
            Json.parseToJsonElement(mdocQuery()).jsonObject.forEach { (name, value) -> put(name, value) }
            put("response_type", "vp_token id_token")
            put("scope", "openid")
            put("id_token_type", "subject_signed")
            put("client_metadata", Json.parseToJsonElement("""{
                "subject_syntax_types_supported":["urn:ietf:params:oauth:jwk-thumbprint"],
                "id_token_signed_response_alg":"ES256",
                "vp_formats_supported":{"mso_mdoc":{"issuerauth_alg_values":[-7],"deviceauth_alg_values":[-7]}}
            }"""))
        }
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(data = data.toString(), selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1"))),
        )
        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            preview.requestId, PresentationSelection(preview.credentialOptions.selections()),
        )
        assertTrue(review.requiresAppReview)
        val subject = assertIs<SelfIssuedIdTokenSubject.JwkThumbprint>(review.claims.idTokenSubject)
        val response = Json.parseToJsonElement(fixture.wallet.submitDigitalCredentialPresentation(review).dataJson).jsonObject
        val jwt = response.getValue("id_token").jsonPrimitive.content
        val claims = Json.parseToJsonElement(jwt.split('.')[1].decodeFromBase64Url().decodeToString()).jsonObject
        assertEquals("origin:${preview.verifiedOrigin}", claims.getValue("aud").jsonPrimitive.content)
        assertEquals(subject.subject, claims.getValue("sub").jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement(subject.publicKeyJwk), claims.getValue("sub_jwk"))
    }

    @Test
    fun requestedMdocImageBytesSurviveRegistrySelectionAndSubmission() = runTest {
        val holderKey = signingKey("image-holder-key")
        val fixture = walletFixtureWithKeys(
            keys = listOf(holderKey),
            credentials = arrayOf(mdocCredential(holderKey = holderKey, imageBytes = IMAGE_BYTES)),
            registrationProjection = RegistryProjection.MdocIdentity,
        )
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                data = dcApiRequestData(
                    credentialQuery = """{
                      "id":"mdl", "format":"mso_mdoc",
                      "meta":{"doctype_value":"$MDOC_DOCTYPE"},
                      "claims":[{"path":["$MDOC_NAMESPACE","arbitrary_attachment"]}]
                    }""",
                ),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1")),
            ),
        )
        val option = preview.credentialOptions.single()
        val disclosure = option.disclosures.single()
        assertTrue(disclosure.required)
        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(
                credentials = preview.credentialOptions.selections(),
                disclosures = emptyList(),
            ),
        )
        assertTrue(review.requiresAppReview)
        val credential = review.claims.credentials.single()
        val attachment = Json.parseToJsonElement(credential.claimsJson).jsonObject.getValue(MDOC_NAMESPACE)
            .jsonObject.getValue("arbitrary_attachment").jsonPrimitive
        assertContentEquals(IMAGE_BYTES, attachment.content.decodeFromBase64Url())
        val location = credential.locations.single { it.isBinary }
        assertEquals("""["$MDOC_NAMESPACE","arbitrary_attachment"]""", location.sourcePathJson)
        assertEquals(location.sourcePathJson, location.receivedPathJson)
        assertEquals(3, credential.locations.size)
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)
        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        val deviceResponse = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(
            fixture.presentationFor("mdl", data).decodeFromBase64Url(),
        )
        val items = assertNotNull(deviceResponse.documents).single().issuerSigned.namespaces
            ?.get(MDOC_NAMESPACE)?.entries
        val item = assertNotNull(items).single().value
        assertEquals("arbitrary_attachment", item.elementIdentifier)
        assertContentEquals(IMAGE_BYTES, (item.elementValue as CborByteString).toByteArray())
    }

    @Test
    fun requestedSdJwtImageDataSurvivesRegistrySelectionAndExplicitDisclosure() = runTest {
        val imageDataUrl = "data:image/png;base64,$IMAGE_BASE64"
        val issuer = signingKey("image-issuer-key")
        val payload = SDPayload.createSDPayload(
            fullPayload = buildJsonObject {
                put("iss", "https://issuer.example")
                put("vct", SD_JWT_VCT)
                put("arbitrary_attachment", imageDataUrl)
                put("unrequested_attachment", imageDataUrl)
            },
            disclosureMap = SDMap(mapOf(
                "arbitrary_attachment" to SDField(sd = true),
                "unrequested_attachment" to SDField(sd = true),
            )),
        )
        val provider = Crypto2AsyncJWTCryptoProvider(
            mapOf("issuer" to Crypto2SdJwtKey(issuer, JwsAlgorithm.ES256)),
        )
        val signed = SDJwt.createFromSignedJwt(
            signedJwt = provider.sign(payload.undisclosedPayload, "issuer", "dc+sd-jwt", emptyMap()),
            sdPayload = payload,
        )
        val fixture = walletFixture(StoredCredential(
            id = "pid-1",
            credential = CredentialParser.detectAndParse(signed.toString()).second,
        ))
        val preview = fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(
            data = dcApiRequestData(credentialQuery = """{
              "id":"pid", "format":"dc+sd-jwt",
              "meta":{"vct_values":["$SD_JWT_VCT"]},
              "claims":[{"path":["arbitrary_attachment"]}]
            }"""),
            selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
        ))
        val option = preview.credentialOptions.single()
        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(
                credentials = preview.credentialOptions.selections(),
                disclosures = listOf(PresentationDisclosureSelection(
                option.queryId, option.credential.id, option.disclosures.single { it.requested }.path,
            )),
            ),
        )
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)
        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        val presented = SDJwt.parse(fixture.presentationFor("pid", data))
        assertEquals(imageDataUrl, presented.fullPayload["arbitrary_attachment"]?.jsonPrimitive?.content)
        assertFalse(presented.fullPayload.containsKey("unrequested_attachment"))
        assertTrue(presented.sdPayload.verifyDisclosures())
    }

    @Test
    fun anUnboundMdocIsRejectedDuringPreview() = runTest {
        val holderKey = signingKey("mdoc-holder-key")
        val fixture = walletFixtureWithKeys(
            keys = listOf(holderKey),
            credentials = arrayOf(mdocCredential(holderKey = holderKey)),
            bindMdocs = false,
        )

        val failure = assertFailsWith<HolderKeyBindingException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    data = mdocQuery(),
                    selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1")),
                )
            )
        }

        assertEquals(HolderKeyBindingErrorCode.BINDING_MISSING, failure.code)
    }

    /**
     * Under `dc_api.jwt` both the OS and the website that called `getCredential` relay the response,
     * so the disclosed claims must be unreadable to both. Asserting the member set is what pins
     * that: a facade emitting `vp_token` alongside `response` would encrypt nothing in practice.
     */
    @Test
    fun anEncryptedResponseModeReturnsOnlyAJweToThePlatform() = runTest {
        val fixture = walletFixture(sdJwtCredential())

        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                data = sdJwtQuery(responseMode = "dc_api.jwt", clientMetadata = ENCRYPTION_CLIENT_METADATA),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
            )
        )

        assertEquals("dc_api.jwt", preview.request.responseMode)

        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(credentials = preview.credentialOptions.selections()),
        )
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)

        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        assertEquals(setOf("response"), data.keys)
        val jwe = assertNotNull(data["response"]?.jsonPrimitive?.content)
        assertEquals(5, jwe.split('.').size, "response is not a compact JWE: $jwe")
        assertFalse(jwe.contains("vp_token"), "the response members leaked outside the JWE ciphertext")
    }

    /**
     * Signed DC API request plus `dc_api.jwt`: the JAR authenticates `client_id`, and the platform
     * still only relays ciphertext. The two protections are independent, so covering them together
     * is what the unsigned+encrypted and signed+cleartext cases cannot.
     */
    @Test
    fun aSignedEncryptedRequestAuthenticatesTheClientAndReturnsOnlyAJwe() = runTest {
        checkSignedEncryptedResponse(DigitalCredentialProtocols.OPENID4VP_SIGNED)
    }

    @Test
    fun aMultisignedEncryptedRequestAuthenticatesTheClientAndReturnsOnlyAJwe() = runTest {
        checkSignedEncryptedResponse(DigitalCredentialProtocols.OPENID4VP_MULTISIGNED)
    }

    private suspend fun checkSignedEncryptedResponse(protocol: String) {
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val encryptionMetadata = ClientMetadata.fromJson(ENCRYPTION_CLIENT_METADATA).getOrThrow()
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf(
                "verifier2" to ClientMetadata(
                    jwks = ClientMetadata.Jwks(
                        listOf(jwkWithKid(verifierKey.getPublicKey().exportJWKObject(), verifierKey.getKeyId())) +
                            encryptionMetadata.jwks?.keys.orEmpty(),
                    ),
                    encryptedResponseEncValuesSupported = encryptionMetadata.encryptedResponseEncValuesSupported,
                )
            ),
        )
        val fixture = walletFixture(sdJwtCredential(), clientIdTrustConfiguration = trust)
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                protocol = protocol,
                data = signedRequestObject(
                    key = verifierKey,
                    multisigned = protocol == DigitalCredentialProtocols.OPENID4VP_MULTISIGNED,
                    unsignedPayload = Json.parseToJsonElement(
                        sdJwtQuery(responseMode = "dc_api.jwt"),
                    ).jsonObject,
                ),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
            )
        )

        assertEquals(protocol, preview.protocol)
        assertEquals("verifier2", preview.request.clientId)
        assertEquals("dc_api.jwt", preview.request.responseMode)
        assertEquals(DigitalCredentialReaderAuthentication.NotApplicable, preview.readerAuthentication)

        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(credentials = preview.credentialOptions.selections()),
        )
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)

        assertEquals(protocol, response.protocol)
        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        assertEquals(setOf("response"), data.keys)
        val jwe = assertNotNull(data["response"]?.jsonPrimitive?.content)
        assertEquals(5, jwe.split('.').size, "response is not a compact JWE: $jwe")
        assertFalse(jwe.contains("vp_token"), "the response members leaked outside the JWE ciphertext")
    }

    @Test
    fun emptyDcqlClaimsAreRejectedBeforeAPreviewSessionIsCreated() = runTest {
        val fixture = walletFixture(sdJwtCredential())

        assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    data = dcApiRequestData(
                        credentialQuery = """{
                          "id":"pid","format":"jwt_vc_json","meta":{},"claims":[]
                        }""",
                    ),
                    selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
                )
            )
        }
    }

    @Test
    fun signedDcApiPreviewRejectsRegisteredAlgorithmsTheHolderKeyCannotSatisfy() = runTest {
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val trust = registeredVerifier(verifierKey, mapOf("dc+sd-jwt" to sdJwtAlgorithms("EdDSA")))
        val fixture = walletFixture(sdJwtCredential(), clientIdTrustConfiguration = trust)

        val error = assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                    data = signedRequestObject(
                        key = verifierKey,
                        unsignedPayload = Json.parseToJsonElement(sdJwtQuery()).jsonObject,
                    ),
                    selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
                )
            )
        }
        assertTrue(error.message.orEmpty().contains("presentation formats", ignoreCase = true))
    }

    @Test
    fun signedDcApiPreviewAcceptsRegisteredAlgorithmsTheHolderKeyCanSatisfy() = runTest {
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val trust = registeredVerifier(verifierKey, mapOf("dc+sd-jwt" to sdJwtAlgorithms("ES256")))
        val fixture = walletFixture(sdJwtCredential(), clientIdTrustConfiguration = trust)
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                data = signedRequestObject(
                    key = verifierKey,
                    unsignedPayload = Json.parseToJsonElement(sdJwtQuery()).jsonObject,
                ),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
            )
        )
        assertEquals("pid-1", preview.credentialOptions.single().credential.id)
    }

    @Test
    fun mixedFormatPreviewDoesNotOfferACredentialOutsideItsRegisteredAlgorithms() = runTest {
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val trust = registeredVerifier(
            verifierKey,
            mapOf(
                "jwt_vc_json" to buildJsonObject {
                    put("alg_values", buildJsonArray { add(JsonPrimitive("ES256")) })
                },
                "dc+sd-jwt" to sdJwtAlgorithms("EdDSA"),
            ),
        )
        val fixture = walletFixture(sdJwtCredential(), clientIdTrustConfiguration = trust)
        val error = assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                    data = signedRequestObject(
                        key = verifierKey,
                        unsignedPayload = Json.parseToJsonElement(
                            """
                            {
                              "response_type": "vp_token",
                              "response_mode": "dc_api",
                              "nonce": "nonce-123",
                              "dcql_query": {
                                "credentials": [
                                  {"id": "pid", "format": "jwt_vc_json", "meta": {}, "claims": [{"path": ["type"]}]},
                                  {"id": "sd", "format": "dc+sd-jwt", "meta": {"vct_values": ["$SD_JWT_VCT"]}, "claims": [{"path": ["family_name"]}]}
                                ],
                                "credential_sets": [{"required": true, "options": [["pid"], ["sd"]]}]
                              }
                            }
                            """.trimIndent(),
                        ).jsonObject,
                    ),
                    selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
                ),
            )
        }
        assertTrue(error.message.orEmpty().contains("satisfy", ignoreCase = true))
    }

    @Test
    fun signedDcApiPreviewKeepsAnMdocSignedByItsBoundKeyWhenTheDefaultKeyCannot() = runTest {
        assertBoundMdocOffered(withSdJwtAlternative = true)
    }

    @Test
    fun signedDcApiPreviewKeepsASoleMdocSignedByItsBoundKeyWhenTheDefaultKeyCannot() = runTest {
        assertBoundMdocOffered(withSdJwtAlternative = false)
    }

    private suspend fun assertBoundMdocOffered(withSdJwtAlternative: Boolean) {
        val defaultKey = ed25519SigningKey("default-ed25519")
        val mdocKey = signingKey("mdoc-p256")
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val formats = buildMap {
            put("mso_mdoc", buildJsonObject {
                put("deviceauth_alg_values", buildJsonArray { add(JsonPrimitive(-7)) })
            })
            if (withSdJwtAlternative) put("dc+sd-jwt", sdJwtAlgorithms("Ed25519"))
        }
        val fixture = walletFixtureWithKeys(
            keys = listOf(defaultKey, mdocKey),
            credentials = arrayOf(mdocCredential(holderKey = mdocKey)),
            clientIdTrustConfiguration = registeredVerifier(verifierKey, formats),
        )
        val payload = if (withSdJwtAlternative) {
            """
            {
              "response_type": "vp_token",
              "response_mode": "dc_api",
              "nonce": "nonce-123",
              "dcql_query": {
                "credentials": [
                  $mdocCredentialQuery,
                  {"id": "sd", "format": "dc+sd-jwt", "meta": {"vct_values": ["$SD_JWT_VCT"]}, "claims": [{"path": ["family_name"]}]}
                ],
                "credential_sets": [{"required": true, "options": [["mdl"], ["sd"]]}]
              }
            }
            """
        } else mdocQuery()
        try {
            val preview = fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                    data = signedRequestObject(verifierKey, Json.parseToJsonElement(payload).jsonObject),
                    selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1")),
                ),
            )
            assertEquals("mdl-1", preview.credentialOptions.single().credential.id)
        } finally {
            fixture.wallet.close()
        }
    }

    /**
     * `dc_api.jwt` without usable verifier encryption keys must fail rather than degrade to a
     * cleartext response, which the verifier would still accept as an answer to its encrypted request.
     *
     * It must fail at *preview*: a successful preview has already matched DCQL over the store and
     * returned the matches to the caller, so an unanswerable request would still have disclosed what
     * the wallet holds. Only the platform selection may be resolved before that check.
     */
    @Test
    fun anUnusableEncryptedResponseConfigurationIsRejectedBeforeAnyCredentialIsMatched() = runTest {
        // Each case is a verifier configuration the wallet cannot encrypt to, paired with why.
        val unusableClientMetadata = listOf(
            "no client_metadata at all" to null,
            "an empty jwks" to """{"jwks": {"keys": []}}""",
            "no key usable for key agreement" to """
                {"jwks": {"keys": [{
                  "kty": "EC", "crv": "P-256", "kid": "sig-key", "use": "sig", "alg": "ES256",
                  "x": "y4ajD4aIXGiLGqiF81nN5HvBFvBEvrZcgFsp5VIJO30",
                  "y": "jyrZRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg"
                }]}}
            """.trimIndent(),
            "an unsupported key-management alg" to """
                {"jwks": {"keys": [{
                  "kty": "EC", "crv": "P-256", "kid": "enc-key", "use": "enc", "alg": "ECDH-ES+A256KW",
                  "x": "y4ajD4aIXGiLGqiF81nN5HvBFvBEvrZcgFsp5VIJO30",
                  "y": "jyrZRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg"
                }]}}
            """.trimIndent(),
            "an unsupported curve" to """
                {"jwks": {"keys": [{
                  "kty": "EC", "crv": "P-224", "kid": "enc-key", "use": "enc", "alg": "ECDH-ES",
                  "x": "y4ajD4aIXGiLGqiF81nN5HvBFvBEvrZcgFsp5VIJO30",
                  "y": "jyrZRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg"
                }]}}
            """.trimIndent(),
            "malformed key material" to """
                {"jwks": {"keys": [{
                  "kty": "EC", "crv": "P-256", "kid": "enc-key", "use": "enc", "alg": "ECDH-ES",
                  "x": "not-base64url-coordinates"
                }]}}
            """.trimIndent(),
            // A verifier publishing its private key is either compromised or misconfigured; either
            // way the wallet must not encrypt to it as though the key were confidential.
            "a private key published as the recipient" to """
                {"jwks": {"keys": [{
                  "kty": "EC", "crv": "P-256", "kid": "enc-key", "use": "enc", "alg": "ECDH-ES",
                  "x": "y4ajD4aIXGiLGqiF81nN5HvBFvBEvrZcgFsp5VIJO30",
                  "y": "jyrZRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg",
                  "d": "9s7NRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg"
                }]}}
            """.trimIndent(),
            // A usable key, but no content-encryption algorithm in common.
            "no compatible content encryption" to """
                {
                  "jwks": {"keys": [{
                    "kty": "EC", "crv": "P-256", "kid": "enc-key", "use": "enc", "alg": "ECDH-ES",
                    "x": "y4ajD4aIXGiLGqiF81nN5HvBFvBEvrZcgFsp5VIJO30",
                    "y": "jyrZRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg"
                  }]},
                  "encrypted_response_enc_values_supported": ["XC20P"]
                }
            """.trimIndent(),
        )

        unusableClientMetadata.forEach { (why, clientMetadata) ->
            val fixture = walletFixture(sdJwtCredential())
            val registryEntryId = fixture.registryEntryId("pid-1")
            // Registration itself reads the store, so count only what the preview reads.
            fixture.forgetCredentialReads()

            assertFailsWith<IllegalArgumentException>("dc_api.jwt with $why was previewed") {
                fixture.wallet.previewDigitalCredentialPresentation(
                    dcApiRequest(
                        data = sdJwtQuery(responseMode = "dc_api.jwt", clientMetadata = clientMetadata),
                        selectedRegistryEntryIds = listOf(registryEntryId),
                    )
                )
            }

            assertEquals(
                listOf("pid-1"), // Only the registry lookup may read the credential.
                fixture.credentialReads(),
                "dc_api.jwt with $why matched credentials before rejecting the request",
            )
        }
    }

    /**
     * The OS matcher may hand back an entry id from a registry projection the wallet has since
     * replaced. Resolving that against the current store would either present the wrong credential
     * or silently widen the selection to everything, so it must be rejected by identity.
     */
    @Test
    fun aStaleRegistrySelectionIsRejectedBeforeAnyCredentialIsMatched() = runTest {
        val fixture = walletFixture(sdJwtCredential())

        val failure = assertFailsWith<StaleRegistryEntryException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    data = sdJwtQuery(),
                    selectedRegistryEntryIds = listOf("dc-entry-from-a-replaced-projection"),
                )
            )
        }

        assertEquals("dc-entry-from-a-replaced-projection", failure.registryEntryId)
    }

    /**
     * Credential Manager can return several entries for one request. Every returned entry must
     * become an offered option - dropping one would silently narrow the user's choice - and an entry
     * the OS did not return must not be presentable, even though it satisfies the same query.
     */
    @Test
    fun everySelectedRegistryEntryBecomesAnOfferedOptionAndUnselectedOnesStayUnpresentable() = runTest {
        val fixture = walletFixture(
            sdJwtCredential(id = "pid-1"),
            sdJwtCredential(id = "pid-2"),
            sdJwtCredential(id = "pid-3"),
        )

        val entries = listOf(fixture.registryEntryId("pid-3"), fixture.registryEntryId("pid-1"))
        fixture.forgetCredentialReads()
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(data = sdJwtQuery(multiple = true), selectedRegistryEntryIds = entries)
        )

        assertEquals(listOf("pid-1", "pid-3"), preview.credentialOptions.map { it.credential.id })
        assertTrue(preview.credentialOptions.all { it.multiple })
        assertEquals(setOf("pid-1", "pid-3"), fixture.credentialReads().toSet())

        assertFailsWith<IllegalArgumentException> {
            fixture.wallet.reviewDigitalCredentialPresentation(
                requestId = preview.requestId,
                selection = PresentationSelection(
                    credentials = listOf(
                    PresentationCredentialSelection(
                        preview.credentialOptions.first().queryId,
                        "pid-2",
                    ),
                ),
                ),
            )
        }
    }

    /**
     * Credential Manager evaluates each registry entry independently, so two same-VCT
     * credentials both appear even when the DCQL query defaults to `multiple=false`.
     * After the user picks the second entry, rematching the whole store would keep
     * only the first match and reject the selection. Preview and submit must honour
     * the OS-selected credential.
     */
    @Test
    fun selectingTheSecondUnconstrainedMatchOfASingleQueryIsPresentable() = runTest {
        val fixture = walletFixture(
            sdJwtCredential(id = "pid-1"),
            sdJwtCredential(id = "pid-2"),
        )

        val selected = fixture.registryEntryId("pid-2")
        fixture.forgetCredentialReads()
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(data = sdJwtQuery(), selectedRegistryEntryIds = listOf(selected))
        )

        assertEquals("pid-2", preview.credentialOptions.single().credential.id)
        val review = fixture.wallet.reviewDigitalCredentialPresentation(
            requestId = preview.requestId,
            selection = PresentationSelection(credentials = preview.credentialOptions.selections()),
        )
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)

        assertEquals(setOf("pid-2"), fixture.credentialReads().toSet())
        val data = Json.parseToJsonElement(response.dataJson).jsonObject
        assertTrue(
            fixture.presentationFor("pid", data).isNotBlank(),
            "vp_token missing for the OS-selected second match: $data",
        )
    }

    @Test
    fun mdocPaymentBindsFreshApprovalToTheSelectedDeviceKeyOnly() = runTest {
        val provider = SyntheticPaymentProvider.create()
        val payment = TransactionDataProfile.payment(allowMdoc = true)
        val transaction = """{"type":"urn:eudi:sca:payment:1","credential_ids":["mdl"],"payload":{"transaction_id":"sample","amount":12.5,"currency":"EUR","payee":{"name":"Shop","id":"shop"}}}""".encodeToByteArray().encodeToBase64Url()
        val ordinary = signingKey("unrelated-default-key")
        var ordinarySignatures = 0
        val other = object : Crypto2Key by ordinary {
            override val capabilities = ordinary.capabilities.copy(signer = Signer { data, algorithm ->
                ordinarySignatures++
                requireNotNull(ordinary.capabilities.signer).sign(data, algorithm)
            })
        }
        val keys = listOf(other, provider.key)
        suspend fun fixture(profile: TransactionDataProfile, authorized: Boolean = true, lazy: Boolean = false) = walletFixtureWithKeys(
            keys, arrayOf(
                mdocCredential("ordinary", holderKey = other, docType = "org.example.companion"),
                mdocCredential("card", holderKey = provider.key,
                    keyAuthorizations = if (authorized) KeyAuthorization(namespaces = listOf(payment.type)) else null),
            ),
            transactionDataProfiles = if (lazy) emptyList() else listOf(profile),
            transactionDataProfilesLoader = if (lazy) ({ listOf(profile) }) else null,
            paymentProvider = provider,
        )
        suspend fun Fixture.review(items: List<String> = listOf(transaction)): DigitalCredentialReview {
            fun query(id: String, type: String) = """{"id":"$id","format":"mso_mdoc","meta":{"doctype_value":"$type"},"claims":[{"path":["$MDOC_NAMESPACE","given_name"]}]}"""
            val request = dcApiRequestData(
                credentialQuery = query("other", "org.example.companion") + "," + query("mdl", MDOC_DOCTYPE),
                transactionData = items,
            )
            val preview = wallet.previewDigitalCredentialPresentation(dcApiRequest(data = request))
            val selection = preview.credentialOptions.selections()
            assertEquals(setOf("ordinary", "card"), selection.map { it.credentialId }.toSet())
            return wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(selection))
        }

        assertFailsWith<PaymentConsentException> { fixture(TransactionDataProfile.payment()).review() }
        for (allowMdoc in listOf(false, true)) {
            val lazy = fixture(TransactionDataProfile.payment(allowMdoc = allowMdoc), lazy = true)
            lazy.review(emptyList())
            if (allowMdoc) assertTrue(lazy.review().transactions.single().isMdocPayment)
            else assertFailsWith<PaymentConsentException> { lazy.review() }
        }
        val missingGrant = fixture(payment, authorized = false)
        assertFailsWith<IllegalArgumentException> { missingGrant.wallet.submitDigitalCredentialPresentation(missingGrant.review()) }
        assertEquals(0, provider.inspections)

        val fixture = fixture(payment)
        val review = fixture.review()
        assertTrue(review.requiresAppReview)
        val item = review.transactions.single()
        assertEquals("mdl", item.authorizer.queryId)
        assertTrue(item.isMdocPayment)
        assertTrue(item.requiresUnsignedRequestWarning)
        assertEquals(null, item.payment)
        assertEquals("Shop", Json.parseToJsonElement(item.detailsJson).jsonObject.getValue("payload")
            .jsonObject.getValue("payee").jsonObject.getValue("name").jsonPrimitive.content)
        provider.policy = KeyUseAuthorizationPolicy.None
        assertFailsWith<KeyUseAuthorizationException> { fixture.wallet.submitDigitalCredentialPresentation(review) }
        provider.policy = KeyUseAuthorizationPolicy.BiometricTimedReuse(10)
        assertFailsWith<KeyUseAuthorizationException> { fixture.wallet.submitDigitalCredentialPresentation(fixture.review()) }
        provider.freshSupported = true
        provider.freshFailure = CancellationException("prompt cancelled")
        val cancelled = fixture.review()
        assertFailsWith<CancellationException> { fixture.wallet.submitDigitalCredentialPresentation(cancelled) }
        assertFailsWith<PresentationReviewChangedException> { fixture.wallet.submitDigitalCredentialPresentation(cancelled) }
        assertEquals(0, provider.freshSignatures)
        assertEquals(0, ordinarySignatures)
        provider.freshFailure = null
        repeat(2) {
            val approved = fixture.review()
            val response = fixture.wallet.submitDigitalCredentialPresentation(approved)
            assertFails { fixture.wallet.submitDigitalCredentialPresentation(approved) }
            val data = Json.parseToJsonElement(response.dataJson).jsonObject
            val companion = fixture.presentationFor("other", data)
            val otherDocument = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(companion.decodeFromBase64Url()).documents!!.single()
            assertTrue(assertNotNull(otherDocument.deviceSigned).namespaces.value.entries.isEmpty())
            val vp = fixture.presentationFor("mdl", data)
            val document = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(vp.decodeFromBase64Url()).documents!!.single()
            val signed = assertNotNull(document.deviceSigned)
            val proof = assertNotNull(signed.deviceAuth.deviceSignature)
            val transcript = MdocPresenter.buildDcApiSessionTranscript("https://verifier.example", "nonce-123", null)
            val signedBytes = MdocCryptoHelper.buildDeviceAuthenticationBytes(transcript, document.docType, signed.namespaces)
            assertTrue(proof.verifyDetached(provider.key, signedBytes, Cose.Algorithm.ES256))
            assertFalse(proof.verifyDetached(keys.first(), signedBytes, Cose.Algorithm.ES256))
            val entry = signed.namespaces.value.entries.getValue(payment.type).entries.single()
            assertEquals("transaction_data_hash", entry.key)
            assertEquals("IWMBOPeIF1SHblCeB14ohOJJkCUHhZDpTCV1Nm8iqjk", (entry.value as ByteArray).encodeToBase64Url())
        }
        assertEquals(provider.key.storedKey, provider.freshKey)
        assertEquals(2, ordinarySignatures)
        assertEquals(4, provider.freshAuthorizations)
        assertEquals(2, provider.freshSignatures)
        assertEquals(0, provider.signatures)
        fixture.wallet.submitDigitalCredentialPresentation(fixture.review(emptyList()))
        assertEquals(1, provider.signatures)
        assertEquals(2, provider.freshSignatures)
    }

    private val paymentProfile = TransactionDataProfile(
        PAYMENT_TYPE,
        detailsSchemaJson = """{
            "type":"object","required":["amount","currency"],"additionalProperties":false,
            "properties":{
                "amount":{"type":"string","pattern":"^[0-9]+[.][0-9]{2}$"},
                "currency":{"type":"string","pattern":"^[A-Z]{3}$"}
            }
        }""",
        displayName = "Payment Authorization",
    )

    @Test
    fun invalidCustomTermsCannotReachReview() = runTest {
        val fixture = walletFixture(sdJwtCredential(), transactionDataProfiles = listOf(paymentProfile))
        for (details in listOf(
            """"amount":"42.00","currency":"EUR","extra":"repeat"""",
            """"amount":"100.00","\u0061mount":"42.00","currency":"EUR"""",
            """"amount":"42.00"""",
            """"amount":42,"currency":"EUR"""",
            """"amount":"-42","currency":"EUR"""",
        )) {
            val entry = """{"type":"$PAYMENT_TYPE","credential_ids":["pid"],$details}""".encodeToByteArray().encodeToBase64Url()
            val failure = assertFailsWith<IllegalArgumentException> {
                fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(data = sdJwtQuery(transactionData = listOf(entry))))
            }
            assertTrue(failure.message.orEmpty().contains("transaction_data"))
        }
    }

    @Test
    fun multipleQueryStillNeedsExactlyOneTransactionAuthorizer() = runTest {
        val fixture = walletFixture(sdJwtCredential(), sdJwtCredential("pid-2"), transactionDataProfiles = listOf(paymentProfile))
        val preview = fixture.wallet.previewDigitalCredentialPresentation(dcApiRequest(
            data = sdJwtQuery(multiple = true, transactionData = listOf(paymentTransactionData())),
        ))
        val options = preview.credentialOptions.selections()
        assertEquals(2, options.size)
        val failure = assertFailsWith<IllegalArgumentException> {
            fixture.wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(options))
        }
        assertTrue(failure.message.orEmpty().contains("exactly one"))
        fixture.wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(options.takeLast(1)))
    }

    @Test
    fun reviewAndProofBindEveryTransactionToTheSelectedCredentialInRequestOrder() = runTest {
        val fixture = walletFixture(sdJwtCredential(), transactionDataProfiles = listOf(paymentProfile))
        // Deliberate whitespace and member ordering. Proof hashes cover the encoded strings exactly.
        val second = """{ "currency":"USD", "amount":"21.50","credential_ids":["pid"],"type":"$PAYMENT_TYPE" }"""
            .encodeToByteArray().encodeToBase64Url()
        val preview = fixture.wallet.previewDigitalCredentialPresentation(
            dcApiRequest(
                data = sdJwtQuery(transactionData = listOf(paymentTransactionData(), second)),
                selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
            )
        )
        assertEquals(listOf("pid"), preview.request.transactionData.first().credentialQueryIds)
        val selected = preview.credentialOptions.selections()
        val review = fixture.wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(selected))
        assertTrue(review.requiresAppReview)
        assertEquals(listOf("42.00" to "EUR", "21.50" to "USD"), review.transactions.map { item ->
            assertEquals(PAYMENT_TYPE, item.type)
            assertEquals("Payment Authorization", item.displayName)
            assertEquals(selected.single(), item.authorizer)
            assertEquals(null, item.payment)
            val details = Json.parseToJsonElement(item.detailsJson).jsonObject
            details.getValue("amount").jsonPrimitive.content to details.getValue("currency").jsonPrimitive.content
        })
        val response = fixture.wallet.submitDigitalCredentialPresentation(review)
        val presentation = fixture.presentationFor("pid", Json.parseToJsonElement(response.dataJson).jsonObject)
        val kbJwtPayload = Json.parseToJsonElement(
            base64Url.decode(presentation.substringAfterLast('~').split('.')[1]).decodeToString(),
        ).jsonObject
        assertEquals(listOf(
            "PPQO3YxsB9fEJSXz9N8NPRRxLXwaZbSyltCjBOncP0E",
            "CwmlfJ0CNNjTG1hyd-tXDhBW_rzaqF9zQBVBqsaBUiE",
        ), kbJwtPayload.getValue("transaction_data_hashes").jsonArray.map { it.jsonPrimitive.content })
    }

    /**
     * A transaction-data type the wallet holds no profile for is rejected before consent, rather than
     * asking the user to authorize something the provider UI cannot label.
     */
    @Test
    fun anUnconfiguredTransactionDataTypeIsRejectedBeforeConsent() = runTest {
        val fixture = walletFixture(sdJwtCredential())

        assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(
                    data = sdJwtQuery(transactionData = listOf(paymentTransactionData())),
                    selectedRegistryEntryIds = listOf(fixture.registryEntryId("pid-1")),
                )
            )
        }
    }

    /** Annex C requests use the dedicated facade, so the OpenID4VP entry point must turn them away. */
    @Test
    fun annexCRequestsAreNotAcceptedByTheOpenId4VpEntryPoint() = runTest {
        val holderKey = signingKey("annex-c-entrypoint-holder-key")
        val fixture = walletFixtureWithKeys(
            keys = listOf(holderKey),
            credentials = arrayOf(mdocCredential(holderKey = holderKey)),
        )

        assertFailsWith<IllegalArgumentException> {
            fixture.wallet.previewDigitalCredentialPresentation(
                dcApiRequest(data = mdocQuery()).copy(
                    protocol = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
                )
            )
        }
    }

    // -----------------------------------------------------------------------------------------
    // Fixtures
    // -----------------------------------------------------------------------------------------

    internal class ProviderMdoc(val holder: Crypto2Key, val credential: StoredCredential)

    internal suspend fun issueProviderMdoc(): ProviderMdoc {
        val holder = signingKey("platform-holder")
        return ProviderMdoc(holder, mdocCredential(holderKey = holder))
    }

    internal suspend fun registeredMdocRequest(mdoc: ProviderMdoc): Pair<Wallet, DigitalCredentialRequest> {
        val fixture = walletFixtureWithKeys(listOf(mdoc.holder), arrayOf(mdoc.credential))
        return fixture.wallet to dcApiRequest(mdocQuery(), listOf(fixture.registryEntryId("mdl-1")))
    }

    internal suspend fun registeredMultisignedMdocRequest(mdoc: ProviderMdoc, origin: String): Pair<Wallet, DigitalCredentialRequest> {
        val verifier = JWKKey.generate(KeyType.Ed25519)
        val formats = mapOf("mso_mdoc" to buildJsonObject {
            put("deviceauth_alg_values", buildJsonArray { add(JsonPrimitive(-7)) })
        })
        val fixture = walletFixtureWithKeys(
            listOf(mdoc.holder), arrayOf(mdoc.credential),
            clientIdTrustConfiguration = registeredVerifier(verifier, formats),
        )
        return fixture.wallet to DigitalCredentialRequest(
            protocol = DigitalCredentialProtocols.OPENID4VP_MULTISIGNED,
            dataJson = signedRequestObject(verifier, Json.parseToJsonElement(mdocQuery()).jsonObject, multisigned = true, origin = origin),
            verifiedOrigin = origin,
            selectedRegistryEntryIds = listOf(fixture.registryEntryId("mdl-1")),
        )
    }

    private class Fixture(
        val wallet: Wallet,
        private val registry: CapturingRegistry,
        private val credentialStore: RecordingCredentialStore,
    ) {
        fun credentialReads(): List<String> = credentialStore.readIds.toList()

        fun forgetCredentialReads() {
            credentialStore.readIds.clear()
        }

        suspend fun replaceCard(replacement: StoredCredential) {
            val original = requireNotNull(credentialStore.getCredential(replacement.id))
            credentialStore.addCredential(original.copy(credential = replacement.credential))
        }

        fun beforeNextCredentialRead(block: suspend () -> Unit) { credentialStore.beforeNextRead = block }

        /**
         * The registry entry id the platform would have been handed for [credentialId], read back from
         * the published projection rather than recomputed, so no test can pass against an entry id the
         * OS would never have seen.
         */
        suspend fun registryEntryId(credentialId: String): String {
            if (registry.records.isEmpty()) wallet.refreshDigitalCredentialRegistration()
            return assertNotNull(
                registry.records.firstOrNull { it.credentialId == credentialId }?.registryEntryId,
                "wallet did not register '$credentialId': ${registry.records}",
            )
        }

        fun presentationFor(queryId: String, data: JsonObject): String = assertNotNull(
            data["vp_token"]?.jsonObject?.get(queryId)?.jsonArray?.singleOrNull()?.jsonPrimitive?.content,
            "vp_token has no single presentation for query '$queryId': $data",
        )
    }

    private suspend fun walletFixture(
        vararg credentials: StoredCredential,
        transactionDataProfiles: List<TransactionDataProfile> = emptyList(),
        transactionDataProfilesLoader: (suspend () -> List<TransactionDataProfile>)? = null,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    ): Fixture {
        // The DC API is a crypto2-only surface, so the wallet holds nothing but a managed key.
        return walletFixtureWithKeys(
            keys = listOf(signingKey("dc-api-holder-key")),
            credentials = credentials,
            transactionDataProfiles = transactionDataProfiles,
            transactionDataProfilesLoader = transactionDataProfilesLoader,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
        )
    }

    private suspend fun walletFixtureWithKeys(
        keys: List<Crypto2Key>,
        credentials: Array<out StoredCredential>,
        transactionDataProfiles: List<TransactionDataProfile> = emptyList(),
        transactionDataProfilesLoader: (suspend () -> List<TransactionDataProfile>)? = null,
        bindMdocs: Boolean = true,
        paymentProvider: SyntheticPaymentProvider? = null,
        registrationProjection: RegistryProjection = RegistryProjection.Full,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    ): Fixture {
        val registry = CapturingRegistry()
        val keyStore = InMemoryPolicyAwareWalletKeyStore().also { store ->
            keys.forEach { store.addCrypto2Key(it) }
        }
        val bindingWallet = CoreWallet(id = "dc-api-presentation-wallet", keyStores = listOf(keyStore))
        val credentialStore = RecordingCredentialStore().also { store ->
            credentials.forEach { credential ->
                store.addCredential(
                    if (bindMdocs) bindingWallet.withImportedHolderKeyBinding(credential) else credential
                )
            }
        }
        val wallet = Wallet(
            walletId = "dc-api-presentation-wallet",
            keyStore = keyStore,
            didStore = InMemoryDidStore().also {
                it.addDid(WalletDidEntry(did = "did:key:holder", document = JsonObject(emptyMap())))
            },
            credentialStore = credentialStore,

            presentation = PresentationConfiguration(clientIdTrustConfiguration, transactionDataProfiles, transactionDataProfilesLoader = transactionDataProfilesLoader),
            credentialRegistry = registry,
            scaAuthorizer = paymentProvider?.let(::NativeScaPresentationAuthorizer),
            registrationProjection = registrationProjection,
        )
        return Fixture(wallet, registry, credentialStore)
    }

    private suspend fun ed25519SigningKey(id: String): Crypto2Key =
        CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId(id),
                spec = KeySpec.Edwards(EdwardsCurve.ED25519),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )

    private suspend fun signingKey(id: String): Crypto2Key =
        CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId(id),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )

    private fun dcApiRequest(
        data: String,
        selectedRegistryEntryIds: List<String> = emptyList(),
        protocol: String = DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
    ) = DigitalCredentialRequest(
        protocol = protocol,
        dataJson = data,
        verifiedOrigin = "https://verifier.example",
        selectedRegistryEntryIds = selectedRegistryEntryIds,
    )

    private suspend fun registeredVerifier(key: JWKKey, formats: Map<String, JsonObject>): ClientIdTrustConfiguration {
        val jwk = jwkWithKid(key.getPublicKey().exportJWKObject(), key.getKeyId())
        val metadata = ClientMetadata(jwks = ClientMetadata.Jwks(listOf(jwk)), vpFormatsSupported = formats)
        return ClientIdTrustConfiguration(preRegisteredClients = mapOf("verifier2" to metadata))
    }

    private fun sdJwtAlgorithms(algorithm: String) = buildJsonObject {
        val algorithms = buildJsonArray { add(JsonPrimitive(algorithm)) }
        put("sd-jwt_alg_values", algorithms)
        put("kb-jwt_alg_values", algorithms)
    }

    private suspend fun signedRequestObject(
        key: JWKKey,
        unsignedPayload: JsonObject,
        multisigned: Boolean = false,
        origin: String = "https://verifier.example",
    ): String {
        val payload = buildJsonObject {
            unsignedPayload.forEach { (name, value) ->
                if (name != "client_id") put(name, value)
            }
            if (!multisigned) put("client_id", "verifier2")
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
            put("expected_origins", buildJsonArray { add(JsonPrimitive(origin)) })
        }
        val requestObject = key.signJws(payload.toString().encodeToByteArray(), buildJsonObject {
            put("typ", "oauth-authz-req+jwt")
            if (multisigned) put("client_id", "verifier2")
        })
        if (!multisigned) return buildJsonObject { put("request", JsonPrimitive(requestObject)) }.toString()
        val (header, encodedPayload, signature) = requestObject.split('.')
        return buildJsonObject {
            put("request", buildJsonObject {
                put("payload", encodedPayload)
                put("signatures", buildJsonArray {
                    add(buildJsonObject {
                        put("protected", header)
                        put("signature", signature)
                    })
                })
            })
        }.toString()
    }

    private fun sdJwtQuery(
        responseMode: String = "dc_api",
        clientMetadata: String? = null,
        transactionData: List<String> = emptyList(),
        multiple: Boolean = false,
    ): String = dcApiRequestData(
        responseMode = responseMode,
        clientMetadata = clientMetadata,
        transactionData = transactionData,
        credentialQuery = """
            {
              "id": "pid",
              "format": "dc+sd-jwt",
              "multiple": $multiple,
              "meta": {"vct_values": ["$SD_JWT_VCT"]},
              "claims": [{"path": ["family_name"]}]
            }
        """.trimIndent(),
    )

    private val mdocCredentialQuery = """
        {
          "id": "mdl",
          "format": "mso_mdoc",
          "meta": {"doctype_value": "$MDOC_DOCTYPE"},
          "claims": [{"path": ["$MDOC_NAMESPACE", "given_name"]}]
        }
    """.trimIndent()

    private fun mdocQuery(): String = dcApiRequestData(credentialQuery = mdocCredentialQuery)

    private fun dcApiRequestData(
        credentialQuery: String,
        responseMode: String = "dc_api",
        clientMetadata: String? = null,
        transactionData: List<String> = emptyList(),
    ): String = buildString {
        append("""{"response_type":"vp_token","response_mode":"$responseMode","nonce":"nonce-123",""")
        // A request-supplied client_id the unsigned protocol must ignore rather than trust.
        append(""""client_id":"attacker-supplied",""")
        clientMetadata?.let { append(""""client_metadata":$it,""") }
        if (transactionData.isNotEmpty()) {
            append(""""transaction_data":[${transactionData.joinToString(",") { "\"$it\"" }}],""")
        }
        append(""""dcql_query":{"credentials":[$credentialQuery]}}""")
    }

    /** Base64url `transaction_data` item in the OpenID4VP shape. */
    private fun paymentTransactionData(): String =
        """{"type":"$PAYMENT_TYPE","credential_ids":["pid"],"amount":"42.00","currency":"EUR"}"""
            .encodeToByteArray()
            .encodeToBase64Url()

    private suspend fun sdJwtCredential(id: String = "pid-1"): StoredCredential = StoredCredential(
        id = id,
        credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
        label = "PID",
    )

    /**
     * Parsed rather than hand-built: the parser is what puts `docType` into `credentialData`, which is
     * the only key DCQL's `doctype_value` constraint reads. A fixture omitting it matches nothing, which
     * would be indistinguishable here from a routing bug.
     */
    @OptIn(ExperimentalUnsignedTypes::class)
    private suspend fun mdocCredential(
        id: String = "mdl-1",
        holderKey: Crypto2Key? = null,
        imageBytes: ByteArray? = null,
        givenName: String = "Inga",
        additionalName: String? = null,
        keyAuthorizations: KeyAuthorization? = null,
        docType: String = MDOC_DOCTYPE,
    ): StoredCredential {
        if (holderKey == null) {
            return StoredCredential(
                id = id,
                credential = CredentialParser.detectAndParse(MdocsExamples.mdocsExampleBase64Url).second,
                label = "mDL",
            )
        }
        val issuerKey = signingKey("mdoc-issuer-key")
        val signatureAlgorithm = SignatureAlgorithm.Ecdsa(
            DigestAlgorithm.SHA_256,
            EcdsaSignatureEncoding.DER,
        )
        val certificate = X509CertificateUtil.createSelfSignedCertificate(issuerKey, signatureAlgorithm) {
            subjectDn = "CN=Mobile wallet mdoc test issuer"
        }
        val holderPublicJwk = holderKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk
        val issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = issuerKey,
            signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = listOf(CoseCertificate(certificate.encodedDer.toByteArray())),
            holderKey = holderPublicJwk.toCoseKey(),
            keyAuthorizations = keyAuthorizations,
            docType = docType,
            data = MdocIssuer.MdocUniversalIssuanceData(
                namespaces = mapOf(
                    MDOC_NAMESPACE to buildJsonObject {
                        put("given_name", givenName)
                        additionalName?.let { put(it, "Other") }
                        if (imageBytes != null) put("arbitrary_attachment", JsonPrimitive("image"))
                    }
                )
            ),
            valueMappingFunction = { docType, namespace, name, value ->
                if (name == "arbitrary_attachment" && imageBytes != null) CborByteString(imageBytes)
                else MdocIssuer.defaultSchemalessMappingFunction(docType, namespace, name, value)
            },
        )
        val raw = coseCompliantCbor.encodeToByteArray(
            Document.serializer(),
            Document(docType = docType, issuerSigned = issuerSigned),
        ).encodeToBase64Url()
        return StoredCredential(
            id = id,
            credential = CredentialParser.detectAndParse(raw).second,
            label = "mDL",
        )
    }

    private fun List<PresentationCredentialOption>.selections() =
        map { PresentationCredentialSelection(it.queryId, it.credential.id) }

    /** iOS public-key export omits kid; ResponseEncryption requires one on every JWKS entry. */
    private fun jwkWithKid(jwk: JsonObject, kid: String): JsonObject =
        if (!jwk["kid"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) jwk
        else JsonObject(jwk.toMap() + ("kid" to JsonPrimitive(kid)))

    /** Records full reads separately from ID lookups. */
    private class RecordingCredentialStore : WalletCredentialStore, WalletCredentialIdIndex {
        private val credentials = mutableMapOf<String, StoredCredential>()
        val readIds = mutableListOf<String>()
        override suspend fun orderedCredentialIds() = credentials.keys.toList()
        var beforeNextRead: (suspend () -> Unit)? = null

        override suspend fun getCredential(id: String): StoredCredential? {
            readIds += id
            beforeNextRead?.also { beforeNextRead = null }?.invoke()
            return credentials[id]
        }

        override suspend fun listCredentials(): Flow<StoredCredential> {
            readIds += credentials.keys
            beforeNextRead?.also { beforeNextRead = null }?.invoke()
            return credentials.values.toList().asFlow()
        }

        override suspend fun addCredential(entry: StoredCredential) {
            credentials[entry.id] = entry
        }

        override suspend fun removeCredential(id: String): Boolean = credentials.remove(id) != null
    }

    private companion object {
        const val IMAGE_BASE64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg=="
        val IMAGE_BYTES = IMAGE_BASE64.decodeFromBase64()
        const val MDOC_DOCTYPE = "org.iso.18013.5.1.mDL"
        const val MDOC_NAMESPACE = "org.iso.18013.5.1"
        const val SD_JWT_VCT = "https://credentials.example.com/identity_credential"
        const val PAYMENT_TYPE = "payment_authorization"

        /** P-256 `use:enc` verifier key, matching the protocol-level DC API encryption fixture. */
        val ENCRYPTION_CLIENT_METADATA = """
            {
              "jwks": {"keys": [{
                "kty": "EC",
                "crv": "P-256",
                "x": "y4ajD4aIXGiLGqiF81nN5HvBFvBEvrZcgFsp5VIJO30",
                "y": "jyrZRfxKz113LQNg2x5f7Nu4fwW5Ov5gCzhPaTZuTCg",
                "use": "enc",
                "kid": "enc-key",
                "alg": "ECDH-ES"
              }]},
              "encrypted_response_enc_values_supported": ["A256GCM"]
            }
        """.trimIndent()
    }
}

/** Registry that keeps the last published projection so tests can read real entry ids back. */
internal class CapturingRegistry : CredentialRegistry {
    var records: List<RegistryEntry> = emptyList()
    override val capabilities = UnavailableCredentialRegistry.capabilities

    override suspend fun replace(
        registryId: String,
        records: List<RegistryEntry>,
    ): CredentialRegistrationResult {
        this.records = records
        return CredentialRegistrationResult.Applied(records.size)
    }
}
