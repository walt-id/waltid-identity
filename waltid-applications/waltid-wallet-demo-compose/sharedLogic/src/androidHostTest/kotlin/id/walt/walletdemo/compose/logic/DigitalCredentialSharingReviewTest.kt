package id.walt.walletdemo.compose.logic

import id.walt.mdoc.readertrust.ReaderTrustState
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.wallet2.mobile.digitalcredentials.AnnexCDocumentRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCParsedRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCPreview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialPreview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequestInfo
import id.walt.wallet2.mobile.presentation.MetadataDisplay
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.DisclosureDisposition
import id.walt.wallet2.mobile.presentation.PresentationDisclosure
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialReaderAuthentication
import id.walt.wallet2.mobile.presentation.PresentationTransactionData
import id.walt.wallet2.mobile.presentation.VerifierMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The mapping from a platform Digital Credentials preview onto what the user reviews.
 *
 * Everything the review UI can show is decided here, so a dropped transaction or an invented protocol
 * field fails a test instead of shipping a screen that misdescribes the request.
 */
class DigitalCredentialSharingReviewTest {
    @Test
    fun scaPaymentRetainsNestedTransactionDetails() {
        val payment = transactionDataItem("Payment", """{"payload":{"payee":{"name":"Super Store","id":"merchant-001"},"amount":11.56,"currency":"EUR"}}""")
            .copy(type = "urn:eudi:sca:payment:1")
        val review = digitalCredentialPreview(transactionData = listOf(payment)).toSharingReview()
        assertEquals("Super Store", review.request.transactionData.single().textValue("Payee name"))
        assertEquals("11.56", review.request.transactionData.single().textValue("Amount"))
        val transaction = review.request.transactionData.single()
        assertTrue(transaction.isPaymentTransaction)
        assertTrue(WalletDemoPaymentReview.NotRequired.displays(listOf(transaction)).isEmpty())
        val approval = WalletDemoPaymentReview.Mdoc(unsigned = true)
        assertTrue(approval.canConfirm && approval.unsigned)
        val display = approval.displays(listOf(transaction)).single()
        assertTrue(display.requiresUnsignedRequestWarning)
        assertEquals("€11.56", approval.confirmationAmount(listOf(transaction)))
        assertNull(approval.confirmationAmount(listOf(transaction, transaction.copy(id = "another-payment"))))
        assertEquals(listOf(DisplayValue.Text("Super Store"), DisplayValue.NumberValue("11.56"), DisplayValue.Text("EUR")), display.fields
            .filter { it.placement == WalletDemoPaymentFieldPlacement.Prominent }.map { it.item.value })
        assertTrue(display.technical.none { it.pathComponents.getOrNull(1) == "details" })
        listOf(WalletDemoPaymentReview.Loading, WalletDemoPaymentReview.Blocked("Missing issuer instructions")).forEach {
            assertTrue(it.displays(listOf(transaction)).isEmpty(), "Unvalidated values cannot replace required consent")
            assertEquals(false, it.canConfirm)
        }
    }

    /**
     * The presentation signs over transaction_data, so a review that omits it asks the user to
     * authorize a payment they were never shown.
     */
    @Test
    fun reviewCarriesEveryTransactionThePresentationWillAuthorize() {
        val review = digitalCredentialPreview(
            transactionData = listOf(
                transactionDataItem(
                    displayName = "Payment Authorization",
                    detailsJson = """{"merchant_name":"ACME Corp","amount":"42.00","currency":"EUR"}""",
                ),
            ),
        ).toSharingReview()

        val payment = review.request.transactionData.single()
        assertEquals("Payment Authorization", payment.title)
        assertEquals("ACME Corp", payment.textValue("Merchant name"))
        assertEquals("42.00", payment.textValue("Amount"))
        assertEquals("EUR", payment.textValue("Currency"))
        assertTrue(payment.isPaymentTransaction)
        assertEquals(listOf("ACME Corp", "42.00", "EUR"), WalletDemoPaymentReview.NotRequired
            .displays(listOf(payment)).single().fields.map { (it.item.value as DisplayValue.Text).value })
    }

    /** Each item must survive the mapping: showing only the first authorizes the rest unseen. */
    @Test
    fun reviewCarriesEachOfSeveralTransactionDataItems() {
        val review = digitalCredentialPreview(
            transactionData = listOf(
                transactionDataItem("Payment Authorization", """{"amount":"42.00"}"""),
                transactionDataItem("Document Signing", """{"documentDigest":"abc123"}"""),
            ),
        ).toSharingReview()

        assertEquals(
            listOf("Payment Authorization", "Document Signing"),
            review.request.transactionData.map { it.title },
        )
        assertEquals("42.00", review.request.transactionData[0].textValue("Amount"))
        assertEquals("abc123", review.request.transactionData[1].textValue("Document digest"))
        assertEquals(false, review.request.transactionData[1].isPaymentTransaction)
    }

    /**
     * Details that are not a decodable object are still carried verbatim, under a generic label rather
     * than as named fields: dropping them would hide part of what the signature will authorize.
     */
    @Test
    fun undecodableTransactionDetailsStayReviewableVerbatim() {
        val review = digitalCredentialPreview(
            transactionData = listOf(transactionDataItem("Odd Profile", "not-json")),
        ).toSharingReview()

        val odd = review.request.transactionData.single()
        assertEquals("Odd Profile", odd.title)
        assertEquals("not-json", odd.textValue("Details"))
    }

    /**
     * An unsigned Digital Credentials request has no authenticated `client_id`, so the requester is
     * headed by the origin the platform authenticated and nothing is invented to fill the gap.
     */
    @Test
    fun unsignedRequestNamesTheVerifiedOriginAndInventsNoRequestFields() {
        val review = digitalCredentialPreview().toSharingReview()

        val requester = requireNotNull(review.request.requester) { "review has no requester" }
        assertEquals("https://verifier.example", requester.fallbackName)
        assertEquals("https://verifier.example", requester.verifiedOrigin)
        assertNull(requester.display)
        assertEquals("openid4vp-v1-unsigned", review.request.technicalDetails.textValue("Protocol"))
        assertNull(review.request.technicalDetails.textValue("Client ID"))
        assertNull(review.request.reply)
        assertNull(review.request.technicalDetails.textValue("State"))
        // No transaction data was requested, so no authorization section may be offered.
        assertTrue(review.request.transactionData.isEmpty())
    }

    /**
     * A signed Digital Credentials request has an authenticated `client_id`, shown as a technical
     * detail. The platform origin remains the requester heading because it is still what the OS
     * asserted; inventing a display name from the client identifier would mix two identities.
     */
    @Test
    fun signedRequestShowsTheAuthenticatedClientId() {
        val review = digitalCredentialPreview(
            protocol = "openid4vp-v1-signed",
            clientId = "verifier2",
            responseMode = "dc_api.jwt",
        ).toSharingReview()

        val requester = requireNotNull(review.request.requester) { "review has no requester" }
        assertEquals("https://verifier.example", requester.fallbackName)
        assertEquals("openid4vp-v1-signed", review.request.technicalDetails.textValue("Protocol"))
        assertEquals("verifier2", review.request.technicalDetails.textValue("Client ID"))
        assertEquals("dc_api.jwt", review.request.technicalDetails.textValue("Response mode"))
        assertTrue(
            review.request.responseProtection is WalletDemoSharingResponseProtection.Encrypted,
            "signed dc_api.jwt must still report encryption",
        )
    }

    /** Verifier metadata heads the requester when the request published any, over the bare origin. */
    @Test
    fun verifierMetadataOutranksTheOriginAsRequesterIdentity() {
        val review = digitalCredentialPreview(
            verifierMetadata = VerifierMetadata(
                display = MetadataDisplay(
                    name = "Example Verifier",
                    locale = null,
                    logoUri = null,
                    logoAltText = null,
                    description = null,
                ),
                clientUri = "https://verifier.example/about",
                policyUri = "https://verifier.example/privacy",
                termsOfServiceUri = "https://verifier.example/terms",
            ),
        ).toSharingReview()

        val requester = requireNotNull(review.request.requester) { "review has no requester" }
        assertEquals("Example Verifier", requester.display?.name)
        assertEquals("https://verifier.example/about", requester.details.textValue("Client URI"))
        assertEquals("https://verifier.example/privacy", requester.details.textValue("Privacy policy"))
        assertEquals("https://verifier.example/terms", requester.details.textValue("Terms of service"))
    }

    /**
     * Stored issuer card art is sidecar metadata, not credential data. Dropping it on the DC API
     * present path leaves the review painting constructed fallback art.
     */
    @Test
    fun reviewCarriesStoredCredentialDisplayMetadata() {
        val metadataJson = """
            {
              "credentialDisplay": [
                {
                  "name": "Personal ID",
                  "background_image": { "uri": "https://issuer.example/pid-bg.png" }
                }
              ]
            }
        """.trimIndent()
        val review = digitalCredentialPreview(
            credentialOptions = listOf(credentialOption(metadataJson = metadataJson)),
        ).toSharingReview()

        val option = review.credentialOptions.single()
        assertEquals(metadataJson, option.metadataJson)
        assertEquals(
            "https://issuer.example/pid-bg.png",
            option.toSharingInformation(includeDisclosures = false).summary.backgroundImageUri,
        )
    }

    /** The claims the request asks for are reviewed through the ordinary disclosure model. */
    @Test
    fun requestedClaimsAreReviewableAsDisclosures() {
        val review = digitalCredentialPreview().toSharingReview()

        val option = review.credentialOptions.single()
        assertEquals("Driving licence", option.label)
        val disclosure = option.disclosures.single()
        assertEquals("Given name", disclosure.label)
        assertEquals("Ada", disclosure.displayValue)

        val custom = "account_ref.v2"
        val source = credentialOption()
        val field = source.disclosures.single().copy(path = """["org.example","$custom"]""", name = custom)
        val mapped = PresentationCredentialOption(source.queryId, source.credential, disclosures = listOf(field)).toDemoCredentialOption()
        assertEquals(custom, mapped.disclosures.single().label)
    }

    /** `dc_api.jwt` is the only DC API response mode that encrypts, so it is the only one reported so. */
    @Test
    fun responseProtectionFollowsTheResponseMode() {
        val encrypted = digitalCredentialPreview(responseMode = "dc_api.jwt").toSharingReview()
        val encryption = encrypted.request.responseProtection
        assertTrue(encryption is WalletDemoSharingResponseProtection.Encrypted, "expected encryption, got $encryption")
        assertEquals(WalletDemoSharingEncryptionMechanism.DcApiJwt, encryption.mechanism)

        assertEquals(
            WalletDemoSharingResponseProtection.None,
            digitalCredentialPreview(responseMode = "dc_api").toSharingReview().request.responseProtection,
        )
    }

    /**
     * The OpenID4VP DC API has no reader authentication, which maps to no reader-trust state at all rather
     * than to a state that reads as a failed check.
     */
    @Test
    fun protocolWithoutReaderAuthenticationHasNoReaderTrustState() {
        assertNull(digitalCredentialPreview().toSharingReview().request.readerTrust)
    }

    @Test
    fun annexCReaderTrustStatesMapOntoReviewStates() {
        assertEquals(
            WalletDemoReaderTrust.NotAuthenticated,
            annexCPreview(DigitalCredentialReaderAuthentication.NotAuthenticated).toSharingReview().request.readerTrust,
        )
        assertEquals(
            WalletDemoReaderTrust.PendingVerification,
            annexCPreview(DigitalCredentialReaderAuthentication.PendingRawRequest).toSharingReview().request.readerTrust,
        )
        assertEquals(
            WalletDemoReaderTrust.Untrusted("No reader trust policy is configured"),
            annexCPreview(
                DigitalCredentialReaderAuthentication.Verified(ReaderTrustDecision(ReaderTrustState.VALID_BUT_UNTRUSTED, reason = "No reader trust policy is configured")),
            )
                .toSharingReview().request.readerTrust,
        )
        assertEquals(
            WalletDemoReaderTrust.Trusted(null),
            annexCPreview(DigitalCredentialReaderAuthentication.Verified(ReaderTrustDecision(ReaderTrustState.TRUSTED)))
                .toSharingReview().request.readerTrust,
        )
        assertEquals(
            WalletDemoReaderTrust.Trusted("CN=Example Reader"),
            annexCPreview(
                DigitalCredentialReaderAuthentication.Verified(ReaderTrustDecision(ReaderTrustState.TRUSTED, displayName = "CN=Example Reader")),
            ).toSharingReview().request.readerTrust,
        )
    }

    /**
     * Annex C always session-encrypts and carries no OpenID4VP request parameters, so the review states
     * the fixed HPKE suite and lists only the documents the DeviceRequest asked for.
     */
    @Test
    fun annexCReviewStatesItsFixedEncryptionAndRequestedDocuments() {
        val review = annexCPreview(DigitalCredentialReaderAuthentication.NotAuthenticated).toSharingReview()

        val encryption = review.request.responseProtection
        assertTrue(encryption is WalletDemoSharingResponseProtection.Encrypted, "expected encryption, got $encryption")
        assertEquals(WalletDemoSharingEncryptionMechanism.AnnexCHpke, encryption.mechanism)
        assertEquals("DHKEM(P-256, HKDF-SHA256)", encryption.keyManagementAlgorithm)
        assertEquals("AES-128-GCM", encryption.contentEncryptionAlgorithm)
        assertEquals(MDL_DOC_TYPE, review.request.technicalDetails.textValue("Requested documents"))
        assertEquals("https://verifier.example", review.request.requester?.verifiedOrigin)
    }

    @Test
    fun annexCReviewKeepsRetentionAndAllowsOmittingOnlyOptionalDocuments() {
        val preview = annexCPreview(
            readerAuthentication = DigitalCredentialReaderAuthentication.NotAuthenticated,
            credentialOptions = listOf(
                credentialOption(queryId = MDL_DOC_TYPE, credentialId = "credential-1"),
                credentialOption(queryId = PHOTO_ID_DOC_TYPE, credentialId = "credential-2"),
            ),
        )
        val documents = preview.parsedRequest.documents
        val review = preview.copy(
            parsedRequest = AnnexCParsedRequest(listOf(documents.first(), documents.last().copy(mandatory = false))),
        ).toSharingReview()
        val (required, optional) = review.credentialOptions
        assertEquals(true, required.disclosures.single().intentToRetain)
        assertEquals(listOf(listOf(required.queryId)), review.credentialRequirements.single().options)
        assertEquals(setOf(required.selection), review.defaultCredentialSelection())
        assertTrue(review.hasCompleteCredentialSelection(setOf(required.selection, optional.selection)))
        assertTrue(!review.hasCompleteCredentialSelection(setOf(optional.selection)))
        assertTrue(review.allowsCredentialSelection(optional))

        val onlyOptional = review.copy(credentialOptions = listOf(optional), credentialRequirements = emptyList())
        assertTrue(onlyOptional.defaultCredentialSelection().isEmpty())
        assertTrue(onlyOptional.allowsCredentialSelection(optional))
        assertTrue(!onlyOptional.hasCompleteCredentialSelection(emptySet()))
        assertTrue(onlyOptional.hasCompleteCredentialSelection(setOf(optional.selection)))
    }

    private fun digitalCredentialPreview(
        transactionData: List<PresentationTransactionData> = emptyList(),
        verifierMetadata: VerifierMetadata? = null,
        responseMode: String? = "dc_api",
        credentialOptions: List<PresentationCredentialOption> = listOf(credentialOption()),
        protocol: String = "openid4vp-v1-unsigned",
        clientId: String? = null,
    ): DigitalCredentialPreview = DigitalCredentialPreview(
        requestId = "request-1",
        protocol = protocol,
        verifiedOrigin = "https://verifier.example",
        request = DigitalCredentialRequestInfo(
            clientId = clientId,
            verifierMetadata = verifierMetadata,
            nonce = "nonce-123",
            responseMode = responseMode,
            transactionData = transactionData,
        ),
        credentialOptions = credentialOptions,
        credentialRequirements = emptyList(),
        readerAuthentication = DigitalCredentialReaderAuthentication.NotApplicable,
    )

    private fun annexCPreview(
        readerAuthentication: DigitalCredentialReaderAuthentication,
        credentialOptions: List<PresentationCredentialOption> = listOf(
            credentialOption(queryId = MDL_DOC_TYPE),
        ),
    ): AnnexCPreview = AnnexCPreview(
        requestId = "request-1",
        verifiedOrigin = "https://verifier.example",
        parsedRequest = AnnexCParsedRequest(
            documents = credentialOptions.distinctBy { it.queryId }.map { option ->
                AnnexCDocumentRequest(
                    docType = option.queryId,
                    intentToRetain = mapOf(MDL_NAMESPACE to mapOf("given_name" to true)),
                    mandatory = true,
                )
            },
        ),
        credentialOptions = credentialOptions.map { option ->
            PresentationCredentialOption(
                "${credentialOptions.indexOfFirst { it.queryId == option.queryId }}:${option.queryId}",
                option.credential, option.multiple, option.disclosures.map { it.copy(intentToRetain = true) },
            )
        },
        readerAuthentication = readerAuthentication,
    )

    private fun credentialOption(
        queryId: String = "pid",
        credentialId: String = "credential-1",
        metadataJson: String? = null,
    ): PresentationCredentialOption = PresentationCredentialOption(
        queryId = queryId,
        credential = CredentialSummary(credentialId, "mso_mdoc", issuer = "Test Issuer", label = "Driving licence", metadataJson = metadataJson),
        disclosures = listOf(
            PresentationDisclosure(
                path = "$MDL_NAMESPACE/given_name",
                name = "given_name",
                valueJson = "\"Ada\"",
                displayValue = "Ada",
                disposition = DisclosureDisposition.RequiredCleartext,
            ),
        ),
    )

    private fun transactionDataItem(
        displayName: String,
        detailsJson: String,
    ): PresentationTransactionData = PresentationTransactionData(
        type = "org.waltid.transaction-data.${displayName.lowercase().replace(' ', '-')}",
        displayName = displayName,
        credentialQueryIds = listOf("pid"),
        rawJson = detailsJson,
        detailsJson = detailsJson,
    )

    private fun ClaimGroup.textValue(label: String): String? =
        items.firstOrNull { it.label == label }?.let { (it.value as? DisplayValue.Text)?.value ?: it.rawValue }

    private fun List<WalletDemoSharingDetail>.textValue(label: String): String? =
        firstOrNull { it.label == label }?.value

    private companion object {
        const val MDL_DOC_TYPE = "org.iso.18013.5.1.mDL"
        const val PHOTO_ID_DOC_TYPE = "org.iso.23220.photoid.1"
        const val MDL_NAMESPACE = "org.iso.18013.5.1"
    }
}
